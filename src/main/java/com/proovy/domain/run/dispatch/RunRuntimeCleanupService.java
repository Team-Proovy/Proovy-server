package com.proovy.domain.run.dispatch;

import com.proovy.domain.run.brain.CleanupOutcome;
import com.proovy.domain.run.brain.InternalRunWire;
import com.proovy.domain.run.brain.RunRecordState;
import com.proovy.domain.run.brain.RunStatusQuery;
import com.proovy.domain.run.brain.RunStatusResponse;
import com.proovy.domain.run.brain.RuntimeCleanupRequest;
import com.proovy.domain.run.brain.RuntimeCleanupResponse;
import com.proovy.global.infra.brain.BrainCallException;
import com.proovy.global.infra.brain.BrainRunClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Consumes the cascade-independent Brain cleanup outbox. A deleted active run is eligible only
 * after its immutable dispatch deadline, and requires durable receipt of its exact Brain terminal
 * before cleanup can acknowledge it. Wake redelivery and periodic drains share this protocol.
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
            int attempts,
            int attempt,
            String fence,
            boolean retiredTerminalStored) {
    }

    private static final Duration DEFAULT_BUDGET = Duration.ofSeconds(5);

    private static final class CleanupBudgetExpired extends RuntimeException {
    }

    private static final long BASE_BACKOFF_SECONDS = 15L;
    private static final long MAX_BACKOFF_SECONDS = 300L;

    private final JdbcTemplate jdbc;
    private final ObjectProvider<BrainRunClient> brainProvider;
    private final TransactionTemplate cleanupTx;

    public RunRuntimeCleanupService(JdbcTemplate jdbc, ObjectProvider<BrainRunClient> brainProvider,
                                    PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.brainProvider = brainProvider;
        this.cleanupTx = new TransactionTemplate(transactionManager);
        this.cleanupTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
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

    /** Process one wake using a single budget for lock waits, status, and cleanup. */
    public RunCleanupResult tryCleanupRun(UUID runId) {
        return tryCleanupRun(runId, Instant.now().plus(DEFAULT_BUDGET));
    }

    private RunCleanupResult tryCleanupRun(UUID runId, Instant deadline) {
        try {
            List<PendingCleanupRow> rows = database(deadline, () -> jdbc.query("""
                    SELECT source_terminal,
                           request_deadline_at IS NOT NULL AND request_deadline_at <= clock_timestamp(),
                           available_at <= clock_timestamp(),
                           attempts, attempt, fence_token, retired_terminal IS NOT NULL
                    FROM run_runtime_cleanup_outbox
                    WHERE run_id = ? AND completed_at IS NULL
                    """, (rs, rowNum) -> new PendingCleanupRow(rs.getBoolean(1), rs.getBoolean(2),
                    rs.getBoolean(3), rs.getInt(4), rs.getInt(5), rs.getString(6), rs.getBoolean(7)), runId));
            if (rows.isEmpty()) {
                return RunCleanupResult.ALREADY_COMPLETED;
            }
            PendingCleanupRow row = rows.getFirst();
            if (!row.isDue() || (!row.sourceTerminal() && !row.deadlinePassed())) {
                return RunCleanupResult.NOT_DUE_YET;
            }
            BrainRunClient brain = brainProvider.getIfAvailable();
            if (brain == null) {
                return RunCleanupResult.DEFERRED;
            }
            String reason;
            try {
                reason = cleanWithProof(runId, row, brain, deadline);
            } catch (BrainCallException e) {
                reason = e.kind().name();
            }
            if (reason == null) {
                return RunCleanupResult.COMPLETED;
            }
            recordBackoff(runId, row.attempts() + 1, reason, deadline);
            return RunCleanupResult.DEFERRED;
        } catch (CleanupBudgetExpired e) {
            return RunCleanupResult.DEFERRED;
        }
    }

    private String cleanWithProof(UUID runId, PendingCleanupRow row, BrainRunClient brain, Instant deadline) {
        if (!row.sourceTerminal() && !row.retiredTerminalStored()) {
            RunStatusQuery query = RunStatusQuery.of(runId.toString(), row.attempt(), row.fence());
            RunStatusResponse status = withinBudget(brain.status(query, deadline), deadline);
            if (status == null || status.state() != RunRecordState.TERMINAL) {
                // ABSENT can race a request sent before the deadline but still registering in Brain.
                return "RETIRED_TERMINAL_UNPROVEN";
            }
            if (status.attempt() != row.attempt() || !query.fenceToken().equals(status.fenceToken())
                    || status.terminal().attempt() != row.attempt()
                    || !query.fenceToken().equals(status.terminal().fenceToken())) {
                return "RETIRED_FENCE_MISMATCH";
            }
            int stored = database(deadline, () -> jdbc.update("""
                    UPDATE run_runtime_cleanup_outbox
                    SET retired_terminal = CAST(? AS jsonb), retired_terminal_stored_at = clock_timestamp(),
                        updated_at = clock_timestamp()
                    WHERE run_id = ? AND completed_at IS NULL AND retired_terminal IS NULL
                      AND source_terminal = FALSE AND attempt = ? AND fence_token = ?
                    """, new String(InternalRunWire.write(status.terminal()), StandardCharsets.UTF_8),
                    runId, row.attempt(), row.fence()));
            if (stored == 0) {
                return "RETIRED_PROOF_CHANGED";
            }
        }
        RuntimeCleanupResponse response = withinBudget(
                brain.cleanup(RuntimeCleanupRequest.of(runId.toString())), deadline);
        if (response != null && (response.outcome() == CleanupOutcome.CLEANED
                || (response.outcome() == CleanupOutcome.NOOP
                    && (row.sourceTerminal() || response.state() == RunRecordState.ABSENT)))) {
            database(deadline, () -> jdbc.update("""
                    UPDATE run_runtime_cleanup_outbox
                    SET completed_at = clock_timestamp(), retired_terminal = NULL,
                        last_error = NULL, updated_at = clock_timestamp()
                    WHERE run_id = ? AND completed_at IS NULL
                      AND (source_terminal OR retired_terminal IS NOT NULL)
                    """, runId));
            log.info("brain runtime cleanup completed: runId={}, outcome={}, sourceTerminal={}",
                    runId, response.outcome(), row.sourceTerminal());
            return null;
        }
        return response == null ? "EMPTY_RESPONSE" : "OUTCOME_" + response.outcome().name();
    }

    public int drainDueCleanups(int limit) {
        return drainDueCleanups(limit, Instant.now().plus(DEFAULT_BUDGET));
    }

    /** Process due work, including legacy terminal rows, within the caller's shared deadline. */
    public int drainDueCleanups(int limit, Instant deadline) {
        Instant bound = deadline == null ? Instant.now().plus(DEFAULT_BUDGET) : deadline;
        int bounded = Math.max(1, Math.min(limit, 100));
        int completed = 0;
        try {
            database(bound, () -> jdbc.update("""
                    INSERT INTO run_runtime_cleanup_outbox
                        (run_id, source_terminal, request_deadline_at, attempt, fence_token, available_at, created_at, updated_at)
                    SELECT r.run_id, TRUE, r.request_deadline_at, r.attempt, r.fence_token, r.runtime_cleanup_at,
                           clock_timestamp(), clock_timestamp()
                    FROM ai_runs r
                    WHERE r.status IN ('COMPLETED', 'FAILED', 'CANCELED')
                      AND r.attempt >= 1
                      AND r.runtime_cleanup_at <= clock_timestamp()
                      AND NOT EXISTS (SELECT 1 FROM run_runtime_cleanup_outbox o WHERE o.run_id = r.run_id)
                    ORDER BY r.runtime_cleanup_at, r.run_id
                    LIMIT ?
                    ON CONFLICT (run_id) DO NOTHING
                    """, bounded));
            List<UUID> due = database(bound, () -> jdbc.queryForList("""
                    SELECT run_id FROM run_runtime_cleanup_outbox
                    WHERE completed_at IS NULL
                      AND available_at <= clock_timestamp()
                      AND (source_terminal OR request_deadline_at <= clock_timestamp())
                    ORDER BY available_at, run_id
                    LIMIT ?
                    """, UUID.class, bounded));
            for (UUID runId : due) {
                remaining(bound);
                if (tryCleanupRun(runId, bound) == RunCleanupResult.COMPLETED) {
                    completed++;
                }
            }
        } catch (CleanupBudgetExpired e) {
            // The durable row stays eligible for a subsequent wake or drain.
        }
        return completed;
    }

    private <T> T database(Instant deadline, Supplier<T> action) {
        try {
            return withinBudget(Mono.fromCallable(() -> {
                remaining(deadline);
                return cleanupTx.execute(status -> {
                    long millis = Math.max(1, remaining(deadline).toMillis());
                    jdbc.query("SELECT set_config('statement_timeout', ?, TRUE), set_config('lock_timeout', ?, TRUE)",
                            rs -> null, millis + "ms", millis + "ms");
                    remaining(deadline);
                    T result = action.get();
                    remaining(deadline);
                    return result;
                });
            }).subscribeOn(Schedulers.boundedElastic()), deadline);
        } catch (QueryTimeoutException | CannotAcquireLockException e) {
            throw new CleanupBudgetExpired();
        }
    }

    private static <T> T withinBudget(Mono<T> operation, Instant deadline) {
        return operation.timeout(remaining(deadline), Mono.error(new CleanupBudgetExpired())).block();
    }

    private static Duration remaining(Instant deadline) {
        Duration remaining = Duration.between(Instant.now(), deadline);
        if (remaining.isZero() || remaining.isNegative()) {
            throw new CleanupBudgetExpired();
        }
        return remaining;
    }

    private void recordBackoff(UUID runId, int nextAttempts, String error, Instant deadline) {
        long backoffSecs = Math.min(MAX_BACKOFF_SECONDS, BASE_BACKOFF_SECONDS << Math.min(nextAttempts - 1, 5));
        database(deadline, () -> jdbc.update("""
                UPDATE run_runtime_cleanup_outbox
                SET attempts = ?, last_error = ?,
                    available_at = clock_timestamp() + make_interval(secs => ?),
                    updated_at = clock_timestamp()
                WHERE run_id = ? AND completed_at IS NULL AND attempts = ?
                """, nextAttempts, error, (double) backoffSecs, runId, nextAttempts - 1));
        log.info("brain runtime cleanup deferred: runId={}, attempts={}, reason={}, backoffSecs={}",
                runId, nextAttempts, error, backoffSecs);
    }
}
