package com.proovy.domain.run.dispatch;

import com.proovy.domain.run.brain.CleanupOutcome;
import com.proovy.domain.run.brain.RuntimeCleanupRequest;
import com.proovy.domain.run.brain.RuntimeCleanupResponse;
import com.proovy.global.infra.brain.BrainCallException;
import com.proovy.global.infra.brain.BrainRunClient;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Cascade 독립 {@code run_runtime_cleanup_outbox}(V12)의 실제 Brain runtime cleanup 소비자(Slice B P1#3 보강).
 * <p>
 * {@code ai_runs}가 정상 terminal 확정되거나 Note/User hard-delete cascade로 제거되더라도
 * {@code attempt >= 1}이었던 run은 {@code run_runtime_cleanup_outbox}에 내구 보존되며,
 * 이 서비스가 Brain {@code POST /internal/v1/runs/{runId}/cleanup}을 호출해
 * {@code CLEANED}/{@code NOOP} 확인 시 완료 표시하고 {@code PROTECTED}·일시 장애 시 백오프로 재시도한다.
 */
@Slf4j
@Service
public class RunRuntimeCleanupService {

    public enum RunCleanupResult {
        COMPLETED,
        ALREADY_COMPLETED,
        DEFERRED
    }

    private static final long BASE_BACKOFF_SECONDS = 15L;
    private static final long MAX_BACKOFF_SECONDS = 300L;

    private final JdbcTemplate jdbc;
    private final ObjectProvider<BrainRunClient> brainProvider;

    public RunRuntimeCleanupService(JdbcTemplate jdbc, ObjectProvider<BrainRunClient> brainProvider) {
        this.jdbc = jdbc;
        this.brainProvider = brainProvider;
    }

    /** 해당 run의 내구 cleanup outbox 기록(미완료 또는 완료)이 존재하는지 조회한다. */
    public boolean hasDurableCleanupRecord(UUID runId) {
        Boolean exists = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM run_runtime_cleanup_outbox WHERE run_id = ?)",
                Boolean.class, runId);
        return Boolean.TRUE.equals(exists);
    }

    /** 미완료 cleanup outbox 행이 존재하는지 조회한다. */
    public boolean hasPendingCleanupRecord(UUID runId) {
        Boolean exists = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM run_runtime_cleanup_outbox WHERE run_id = ? AND completed_at IS NULL)",
                Boolean.class, runId);
        return Boolean.TRUE.equals(exists);
    }

    /**
     * 단건 run의 Brain runtime cleanup을 시도한다.
     * Brain이 {@code CLEANED} 또는 {@code NOOP}을 반환하면 {@code completed_at}을 기록하고,
     * {@code PROTECTED}이거나 호출 실패 시 시도 횟수를 늘리고 백오프 뒤 재시도 대상으로 남긴다.
     */
    public RunCleanupResult tryCleanupRun(UUID runId) {
        List<Integer> pending = jdbc.queryForList("""
                SELECT attempts FROM run_runtime_cleanup_outbox
                WHERE run_id = ? AND completed_at IS NULL
                """, Integer.class, runId);
        if (pending.isEmpty()) {
            return RunCleanupResult.ALREADY_COMPLETED;
        }
        BrainRunClient brain = brainProvider.getIfAvailable();
        if (brain == null) {
            return RunCleanupResult.DEFERRED;
        }
        int priorAttempts = pending.get(0);
        try {
            RuntimeCleanupResponse response = brain.cleanup(RuntimeCleanupRequest.of(runId.toString())).block();
            if (response != null && (response.outcome() == CleanupOutcome.CLEANED
                    || response.outcome() == CleanupOutcome.NOOP)) {
                jdbc.update("""
                        UPDATE run_runtime_cleanup_outbox
                        SET completed_at = clock_timestamp(), last_error = NULL, updated_at = clock_timestamp()
                        WHERE run_id = ? AND completed_at IS NULL
                        """, runId);
                log.info("brain runtime cleanup completed: runId={}, outcome={}", runId, response.outcome());
                return RunCleanupResult.COMPLETED;
            }
            String reason = response == null ? "EMPTY_RESPONSE" : "OUTCOME_" + response.outcome().name();
            recordBackoff(runId, priorAttempts + 1, reason);
            return RunCleanupResult.DEFERRED;
        } catch (BrainCallException e) {
            recordBackoff(runId, priorAttempts + 1, e.kind().name());
            return RunCleanupResult.DEFERRED;
        } catch (RuntimeException e) {
            recordBackoff(runId, priorAttempts + 1, e.getClass().getSimpleName());
            return RunCleanupResult.DEFERRED;
        }
    }

    /**
     * 기한이 도래한 {@code run_runtime_cleanup_outbox} 대상을 배치 소비한다.
     * 혹시 outbox에 누락된 terminal {@code ai_runs}(attempt >= 1, runtime_cleanup_at 도래)도 먼저 보충한다.
     */
    public int drainDueCleanups(int limit) {
        int bounded = Math.max(1, Math.min(limit, 100));
        jdbc.update("""
                INSERT INTO run_runtime_cleanup_outbox (run_id, available_at, created_at, updated_at)
                SELECT run_id, runtime_cleanup_at, clock_timestamp(), clock_timestamp()
                FROM ai_runs
                WHERE status IN ('COMPLETED', 'FAILED', 'CANCELED')
                  AND attempt >= 1
                  AND runtime_cleanup_at IS NOT NULL
                  AND runtime_cleanup_at <= clock_timestamp()
                ON CONFLICT (run_id) DO NOTHING
                """);
        List<UUID> due = jdbc.queryForList("""
                SELECT run_id FROM run_runtime_cleanup_outbox
                WHERE completed_at IS NULL AND available_at <= clock_timestamp()
                ORDER BY available_at, run_id
                LIMIT ?
                """, UUID.class, bounded);
        int completed = 0;
        for (UUID runId : due) {
            if (tryCleanupRun(runId) == RunCleanupResult.COMPLETED) {
                completed++;
            }
        }
        return completed;
    }

    private void recordBackoff(UUID runId, int nextAttempts, String error) {
        long backoffSecs = Math.min(MAX_BACKOFF_SECONDS, BASE_BACKOFF_SECONDS << Math.min(nextAttempts - 1, 5));
        String truncated = error != null && error.length() > 250 ? error.substring(0, 250) : error;
        jdbc.update("""
                UPDATE run_runtime_cleanup_outbox
                SET attempts = ?, last_error = ?,
                    available_at = clock_timestamp() + make_interval(secs => ?),
                    updated_at = clock_timestamp()
                WHERE run_id = ? AND completed_at IS NULL
                """, nextAttempts, truncated, (double) backoffSecs, runId);
        log.info("brain runtime cleanup deferred: runId={}, attempts={}, reason={}, backoffSecs={}",
                runId, nextAttempts, truncated, backoffSecs);
    }
}
