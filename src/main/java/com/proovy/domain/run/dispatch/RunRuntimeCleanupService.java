package com.proovy.domain.run.dispatch;

import com.proovy.domain.run.brain.CleanupOutcome;
import com.proovy.domain.run.brain.RuntimeCleanupRequest;
import com.proovy.domain.run.brain.RuntimeCleanupResponse;
import com.proovy.global.infra.brain.BrainCallException;
import com.proovy.global.infra.brain.BrainRunClient;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Cascade 독립 {@code run_runtime_cleanup_outbox}(V12)의 실제 Brain runtime cleanup 소비자(Slice B P1#3 보강).
 * <p>
 * <ul>
 *   <li>정상 terminal 확정({@code source_terminal=TRUE}): {@code available_at <= clock_timestamp()} 이후 Brain
 *       {@code /cleanup}을 호출해 {@code CLEANED}/{@code NOOP} 확인 시 완료 표시, {@code PROTECTED}/장애 시 백오프.</li>
 *   <li>활성 run의 Note/User hard-delete cascade({@code source_terminal=FALSE}): 불변 {@code request_deadline_at}·
 *       {@code attempt}·{@code fence_token}을 보존하고 {@code request_deadline_at} 경과 전에는 절대 조기 {@code /cleanup}이나
 *       {@code NOOP} 완료를 기록하지 않는다(메모리 snapshot을 쥔 지연 워커의 신규 POST 가능 구간 차단).</li>
 *   <li>호출 경로: (1) Cloud Tasks 영속 wake ACK 경계({@code InternalRunWorkerService})의 자동 재시도,
 *       (2) {@code local-poll} coordinator 주기 sweep, (3) Task 2.39 {@code MaintenanceJobRunner} 통합용
 *       {@link #drainDueCleanups(int, Instant)} 및 인증된 {@code /runs/repair}.</li>
 * </ul>
 */
@Slf4j
@Service
public class RunRuntimeCleanupService {

    public enum RunCleanupResult {
        /** Brain이 CLEANED/NOOP으로 응답해 outbox 완료 처리됨. */
        COMPLETED,
        /** 이미 완료되었거나 outbox 대상이 없음. */
        ALREADY_COMPLETED,
        /** 아직 기한({@code available_at} 또는 비terminal 삭제의 {@code request_deadline_at})이 도래하지 않음. */
        NOT_DUE_YET,
        /** Brain이 PROTECTED 응답하거나 호출 실패해 백오프 뒤 재시도 필요. */
        DEFERRED
    }

    private record PendingCleanupRow(
            boolean sourceTerminal,
            boolean deadlinePassed,
            boolean isDue,
            int attempts) {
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
     * 단건 run의 Brain runtime cleanup을 보수적 조건 아래 시도한다.
     * 비terminal 삭제 행({@code source_terminal=FALSE})은 {@code request_deadline_at}이 지나기 전에는
     * Brain 호출이나 {@code NOOP} 완료 없이 {@link RunCleanupResult#NOT_DUE_YET}을 반환한다.
     */
    public RunCleanupResult tryCleanupRun(UUID runId) {
        List<PendingCleanupRow> rows = jdbc.query("""
                SELECT source_terminal,
                       (request_deadline_at IS NULL OR request_deadline_at <= clock_timestamp()) AS deadline_passed,
                       (available_at <= clock_timestamp()) AS is_due,
                       attempts
                FROM run_runtime_cleanup_outbox
                WHERE run_id = ? AND completed_at IS NULL
                """, (rs, rowNum) -> new PendingCleanupRow(
                rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3), rs.getInt(4)), runId);
        if (rows.isEmpty()) {
            return RunCleanupResult.ALREADY_COMPLETED;
        }
        PendingCleanupRow row = rows.get(0);
        if (!row.sourceTerminal() && !row.deadlinePassed()) {
            return RunCleanupResult.NOT_DUE_YET;
        }
        if (!row.isDue()) {
            return RunCleanupResult.NOT_DUE_YET;
        }
        BrainRunClient brain = brainProvider.getIfAvailable();
        if (brain == null) {
            return RunCleanupResult.DEFERRED;
        }
        try {
            RuntimeCleanupResponse response = brain.cleanup(RuntimeCleanupRequest.of(runId.toString())).block();
            if (response != null && (response.outcome() == CleanupOutcome.CLEANED
                    || response.outcome() == CleanupOutcome.NOOP)) {
                jdbc.update("""
                        UPDATE run_runtime_cleanup_outbox
                        SET completed_at = clock_timestamp(), last_error = NULL, updated_at = clock_timestamp()
                        WHERE run_id = ? AND completed_at IS NULL
                        """, runId);
                log.info("brain runtime cleanup completed: runId={}, outcome={}, sourceTerminal={}",
                        runId, response.outcome(), row.sourceTerminal());
                return RunCleanupResult.COMPLETED;
            }
            String reason = response == null ? "EMPTY_RESPONSE" : "OUTCOME_" + response.outcome().name();
            recordBackoff(runId, row.attempts() + 1, reason);
            return RunCleanupResult.DEFERRED;
        } catch (BrainCallException e) {
            recordBackoff(runId, row.attempts() + 1, e.kind().name());
            return RunCleanupResult.DEFERRED;
        } catch (RuntimeException e) {
            recordBackoff(runId, row.attempts() + 1, e.getClass().getSimpleName());
            return RunCleanupResult.DEFERRED;
        }
    }

    /** 기한이 도래한 {@code run_runtime_cleanup_outbox} 대상을 배치 소비한다. */
    public int drainDueCleanups(int limit) {
        return drainDueCleanups(limit, null);
    }

    /**
     * Task 2.39 {@code MaintenanceJobRunner} 및 주기 sweep 통합용 유한 시간 예산 배치 소비자.
     * {@code deadline}이 주어지면 해당 시각을 넘기기 전에 중단해 작업 전체 예산을 지킨다.
     */
    public int drainDueCleanups(int limit, Instant deadline) {
        int bounded = Math.max(1, Math.min(limit, 100));
        jdbc.update("""
                INSERT INTO run_runtime_cleanup_outbox
                    (run_id, source_terminal, request_deadline_at, attempt, fence_token, available_at, created_at, updated_at)
                SELECT run_id, TRUE, request_deadline_at, attempt, fence_token, runtime_cleanup_at,
                       clock_timestamp(), clock_timestamp()
                FROM ai_runs
                WHERE status IN ('COMPLETED', 'FAILED', 'CANCELED')
                  AND attempt >= 1
                  AND runtime_cleanup_at IS NOT NULL
                  AND runtime_cleanup_at <= clock_timestamp()
                ON CONFLICT (run_id) DO NOTHING
                """);
        List<UUID> due = jdbc.queryForList("""
                SELECT run_id FROM run_runtime_cleanup_outbox
                WHERE completed_at IS NULL
                  AND available_at <= clock_timestamp()
                  AND (source_terminal = TRUE OR request_deadline_at IS NULL OR request_deadline_at <= clock_timestamp())
                ORDER BY available_at, run_id
                LIMIT ?
                """, UUID.class, bounded);
        int completed = 0;
        for (UUID runId : due) {
            if (deadline != null && !Instant.now().isBefore(deadline)) {
                break;
            }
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
