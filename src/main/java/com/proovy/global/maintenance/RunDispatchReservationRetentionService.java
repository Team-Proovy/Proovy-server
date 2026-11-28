package com.proovy.global.maintenance;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * V12({@code run_dispatch_reservations}) 사전 커밋 지연 wake 예약 메타데이터의 bounded 보존 기간 정리 서비스.
 *
 * <p>보존·안전 불변식:
 * <ul>
 *   <li>{@code state = 'OPEN'} 행은 절대 삭제하지 않는다(커밋 창 만료 fence 소유).</li>
 *   <li>{@code state = 'CLOSED'} 행은 {@code commit_expires_at}과 {@code updated_at} 모두 보존 기간을 경과한 경우에만 삭제한다.</li>
 *   <li>{@code state = 'COMMITTED'} 행은 {@code updated_at}이 보존 기간을 경과했고, 연결된 {@code ai_runs}가
 *       이미 terminal({@code COMPLETED}/{@code FAILED}/{@code CANCELED})이며 {@code COALESCE(completed_at, created_at)}도
 *       보존 기간을 경과한 경우(또는 run 행이 없는 경우)에만 삭제한다. 활성 run 및 최근 종결 run의 중복 전달·재시도 메타데이터는 보존한다.</li>
 *   <li>모든 삭제는 {@code FOR UPDATE OF r SKIP LOCKED} + {@code LIMIT :batchSize} + {@code maxBatches} + 절대 시간 예산으로
 *       엄격히 bound된다(unbounded DELETE 금지).</li>
 *   <li>V12 미적용(pre-V12) DB에서는 {@code to_regclass('public.run_dispatch_reservations')} 확인 후 안전하게 건너뛴다.</li>
 * </ul>
 */
@Slf4j
@Service
public class RunDispatchReservationRetentionService {

    private static final String TABLE_CHECK_SQL =
            "SELECT to_regclass('public.run_dispatch_reservations') IS NOT NULL";

    private static final String BOUNDED_PRUNE_SQL = """
            WITH candidates AS (
                SELECT r.reservation_id
                FROM run_dispatch_reservations r
                LEFT JOIN ai_runs ar ON ar.run_id = r.run_id
                WHERE (
                    r.state = 'CLOSED'
                    AND r.commit_expires_at < ?
                    AND r.updated_at < ?
                ) OR (
                    r.state = 'COMMITTED'
                    AND r.updated_at < ?
                    AND (
                        ar.run_id IS NULL
                        OR (
                            ar.status IN ('COMPLETED', 'FAILED', 'CANCELED')
                            AND COALESCE(ar.completed_at, ar.created_at) < ?
                        )
                    )
                )
                ORDER BY r.updated_at ASC, r.reservation_id ASC
                LIMIT ?
                FOR UPDATE OF r SKIP LOCKED
            )
            DELETE FROM run_dispatch_reservations target
            USING candidates c
            WHERE target.reservation_id = c.reservation_id
            """;

    private final JdbcTemplate jdbcTemplate;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;

    @Autowired
    public RunDispatchReservationRetentionService(JdbcTemplate jdbcTemplate,
                                                  PlatformTransactionManager transactionManager) {
        this(jdbcTemplate, transactionManager, Clock.systemUTC());
    }

    RunDispatchReservationRetentionService(JdbcTemplate jdbcTemplate,
                                           PlatformTransactionManager transactionManager,
                                           Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionManager = transactionManager;
        this.clock = clock;
    }

    public record RetentionPruneResult(int deleted, boolean tablePresent, boolean deferred) {
    }

    public RetentionPruneResult pruneExpiredReservations(
            Duration closedRetention,
            Duration committedRetention,
            int batchSize,
            int maxBatches,
            long timeBudgetMs) {
        return pruneExpiredReservations(
                closedRetention, committedRetention, batchSize, maxBatches, timeBudgetMs, System::nanoTime);
    }

    public RetentionPruneResult pruneExpiredReservations(
            Duration closedRetention,
            Duration committedRetention,
            int batchSize,
            int maxBatches,
            long timeBudgetMs,
            LongSupplier nanoTimeSupplier) {
        int boundedBatchSize = Math.max(1, batchSize);
        int boundedMaxBatches = Math.max(1, maxBatches);
        long boundedBudgetMs = Math.max(1L, timeBudgetMs);
        LongSupplier monoClock = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
        long deadlineNanos = monoClock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(boundedBudgetMs);

        long checkRemainingNanos = deadlineNanos - monoClock.getAsLong();
        if (checkRemainingNanos <= 0L) {
            return new RetentionPruneResult(0, false, true);
        }
        boolean present = isReservationTablePresentRequiresNew(
                Math.max(1L, TimeUnit.NANOSECONDS.toMillis(checkRemainingNanos)));
        if (!present) {
            log.info("[ReservationRetention] run_dispatch_reservations 테이블 미존재(pre-V12)로 보존 정리를 건너뜀");
            return new RetentionPruneResult(0, false, false);
        }
        if (monoClock.getAsLong() >= deadlineNanos) {
            return new RetentionPruneResult(0, true, true);
        }

        Instant now = clock.instant();
        Duration safeClosedRetention = closedRetention != null && !closedRetention.isNegative()
                ? closedRetention
                : Duration.ofHours(24);
        Duration safeCommittedRetention = committedRetention != null && !committedRetention.isNegative()
                ? committedRetention
                : Duration.ofHours(24);

        Timestamp closedCutoff = Timestamp.from(now.minus(safeClosedRetention));
        Timestamp committedCutoff = Timestamp.from(now.minus(safeCommittedRetention));

        int totalDeleted = 0;
        boolean deferred = false;

        for (int batch = 0; batch < boundedMaxBatches; batch++) {
            long remainingNanos = deadlineNanos - monoClock.getAsLong();
            if (remainingNanos <= 0L) {
                deferred = true;
                break;
            }
            long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
            int deleted = deleteOneBatchRequiresNew(closedCutoff, committedCutoff, boundedBatchSize, remainingMs);
            totalDeleted += deleted;
            if (monoClock.getAsLong() >= deadlineNanos) {
                deferred = true;
                break;
            }
            if (deleted < boundedBatchSize) {
                return new RetentionPruneResult(totalDeleted, true, false);
            }
            if (batch + 1 == boundedMaxBatches) {
                deferred = true;
                break;
            }
        }

        if (totalDeleted > 0 || deferred) {
            log.info("[ReservationRetention] V12 예약 메타데이터 보존 정리 완료 - deleted={}, deferred={}",
                    totalDeleted, deferred);
        }
        return new RetentionPruneResult(totalDeleted, true, deferred);
    }

    private boolean isReservationTablePresentRequiresNew(long remainingBudgetMs) {
        long timeoutMs = Math.max(1L, Math.min(Math.max(1L, remainingBudgetMs), 30_000L));
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setReadOnly(true);
        Boolean present = tx.execute(status -> {
            jdbcTemplate.queryForObject(
                    "SELECT set_config('lock_timeout', ?, true)", String.class, timeoutMs + "ms");
            jdbcTemplate.queryForObject(
                    "SELECT set_config('statement_timeout', ?, true)", String.class, timeoutMs + "ms");
            return jdbcTemplate.queryForObject(TABLE_CHECK_SQL, Boolean.class);
        });
        return Boolean.TRUE.equals(present);
    }

    private int deleteOneBatchRequiresNew(Timestamp closedCutoff, Timestamp committedCutoff,
                                          int batchSize, long remainingBudgetMs) {
        long timeoutMs = Math.max(1L, Math.min(Math.max(1L, remainingBudgetMs), 30_000L));
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Integer count = tx.execute(status -> {
            jdbcTemplate.queryForObject(
                    "SELECT set_config('lock_timeout', ?, true)", String.class, timeoutMs + "ms");
            jdbcTemplate.queryForObject(
                    "SELECT set_config('statement_timeout', ?, true)", String.class, timeoutMs + "ms");
            return jdbcTemplate.update(
                    BOUNDED_PRUNE_SQL,
                    closedCutoff,
                    closedCutoff,
                    committedCutoff,
                    committedCutoff,
                    batchSize);
        });
        return count != null ? count : 0;
    }
}
