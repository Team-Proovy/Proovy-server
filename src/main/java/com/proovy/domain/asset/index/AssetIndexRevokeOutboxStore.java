package com.proovy.domain.asset.index;

import com.proovy.global.maintenance.DbDeadlineSupport;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 삭제된 Note Asset PDF에 대한 Brain {@code POST /internal/v1/index/revoke} 멱등 전달용 영속 outbox.
 * <p>
 * 모든 전달 시도는 {@code FOR UPDATE SKIP LOCKED}와 {@code lease_owner}/{@code lease_expires_at}로
 * 선점(claim)·펜싱되어, post-commit 경로와 다중 스케줄러가 동일 항목을 중복 소비하지 않는다.
 * 일시적 장애({@link #recordTransientFailure})는 상한 백오프로 영구 재시도 가능 상태({@code PENDING})를 유지하고,
 * 영구 오류({@link #recordPermanentFailure})만 {@code FAILED}로 기록하며 {@link #requeueFailed(long)}로 재처리할 수 있다.
 */
@Repository
public class AssetIndexRevokeOutboxStore {

    public record RevokeOutboxEntry(
            long id,
            long noteId,
            long assetId,
            UUID jobId,
            String reason,
            String status,
            int attemptCount,
            String leaseOwner) {
    }

    private static final String CLAIM_DUE_SQL = """
            WITH picked AS (
                SELECT id
                FROM asset_index_revoke_outbox
                WHERE status = 'PENDING'
                  AND next_attempt_at <= now()
                  AND (lease_expires_at IS NULL OR lease_expires_at <= now())
                ORDER BY next_attempt_at, id
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            UPDATE asset_index_revoke_outbox o
            SET lease_owner = ?,
                lease_expires_at = now() + make_interval(secs => ?),
                updated_at = now()
            FROM picked
            WHERE o.id = picked.id
            RETURNING o.id, o.note_id, o.asset_id, o.job_id, o.reason, o.status, o.attempt_count, o.lease_owner
            """;

    private static final RowMapper<RevokeOutboxEntry> ROW_MAPPER = AssetIndexRevokeOutboxStore::mapRow;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate boundedTx;

    public AssetIndexRevokeOutboxStore(JdbcTemplate jdbc) {
        this(jdbc, (PlatformTransactionManager) null);
    }

    @Autowired
    public AssetIndexRevokeOutboxStore(JdbcTemplate jdbc, ObjectProvider<PlatformTransactionManager> txManagerProvider) {
        this(jdbc, txManagerProvider != null ? txManagerProvider.getIfAvailable() : null);
    }

    AssetIndexRevokeOutboxStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        if (transactionManager != null) {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.boundedTx = tx;
        } else {
            this.boundedTx = null;
        }
    }

    private <T> T executeBounded(long deadlineNanos, LongSupplier clock, Supplier<T> action) {
        if (!DbDeadlineSupport.isBounded(deadlineNanos)) {
            return action.get();
        }
        LongSupplier effectiveClock = clock != null ? clock : System::nanoTime;
        DbDeadlineSupport.requireRemainingMs(
                deadlineNanos, effectiveClock, DbDeadlineSupport.MAX_SINGLE_STATEMENT_TIMEOUT_MS);
        if (boundedTx == null) {
            return action.get();
        }
        return boundedTx.execute(status -> {
            DbDeadlineSupport.applyToJdbc(
                    jdbc, deadlineNanos, effectiveClock, DbDeadlineSupport.MAX_SINGLE_STATEMENT_TIMEOUT_MS);
            return action.get();
        });
    }

    public long enqueueInCurrentTx(long noteId, long assetId, UUID jobId, String reason) {
        String safeReason = (reason == null || reason.isBlank()) ? "asset_deleted" : reason;
        Long id = jdbc.queryForObject("""
                INSERT INTO asset_index_revoke_outbox (note_id, asset_id, job_id, reason, status, next_attempt_at)
                VALUES (?, ?, ?, ?, 'PENDING', now())
                RETURNING id
                """, Long.class, noteId, assetId, jobId, safeReason);
        return id != null ? id : 0L;
    }

    /** 만기된 PENDING 항목 중 미선점/lease 만료 항목만 SKIP LOCKED로 선점한다. */
    public List<RevokeOutboxEntry> claimDuePending(String owner, Duration leaseTtl, int limit) {
        return claimDuePending(owner, leaseTtl, limit, Long.MAX_VALUE, null);
    }

    public List<RevokeOutboxEntry> claimDuePending(
            String owner, Duration leaseTtl, int limit, long deadlineNanos, LongSupplier clock) {
        if (limit <= 0) {
            return List.of();
        }
        Objects.requireNonNull(owner, "owner");
        return executeBounded(deadlineNanos, clock,
                () -> jdbc.query(CLAIM_DUE_SQL, ROW_MAPPER, limit, owner, seconds(leaseTtl)));
    }

    /** 커밋 직후 즉시 전달 대상 ID 중 아직 미선점인 PENDING 항목만 선점한다. */
    public List<RevokeOutboxEntry> claimPendingByIds(List<Long> ids, String owner, Duration leaseTtl) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Objects.requireNonNull(owner, "owner");
        String placeholders = String.join(", ", Collections.nCopies(ids.size(), "?"));
        String sql = """
                WITH picked AS (
                    SELECT id
                    FROM asset_index_revoke_outbox
                    WHERE id IN (%s)
                      AND status = 'PENDING'
                      AND (lease_expires_at IS NULL OR lease_expires_at <= now())
                    ORDER BY id
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE asset_index_revoke_outbox o
                SET lease_owner = ?,
                    lease_expires_at = now() + make_interval(secs => ?),
                    updated_at = now()
                FROM picked
                WHERE o.id = picked.id
                RETURNING o.id, o.note_id, o.asset_id, o.job_id, o.reason, o.status, o.attempt_count, o.lease_owner
                """.formatted(placeholders);
        List<Object> params = new ArrayList<>(ids.size() + 2);
        params.addAll(ids);
        params.add(owner);
        params.add(seconds(leaseTtl));
        return jdbc.query(sql, ROW_MAPPER, params.toArray());
    }

    public boolean markCompleted(long id, String owner) {
        return markCompleted(id, owner, Long.MAX_VALUE, null);
    }

    public boolean markCompleted(long id, String owner, long deadlineNanos, LongSupplier clock) {
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock, () -> jdbc.update("""
                UPDATE asset_index_revoke_outbox
                SET status = 'COMPLETED',
                    completed_at = now(),
                    lease_owner = NULL,
                    lease_expires_at = NULL,
                    last_error = NULL,
                    updated_at = now()
                WHERE id = ?
                  AND status = 'PENDING'
                  AND lease_owner = ?
                """, id, owner) == 1));
    }

    /** 유한 예산 소진으로 미처리된 선점 행의 lease를 즉시 반납한다(본인 owner일 때만). */
    public int releaseLeases(Collection<Long> ids, String owner) {
        return releaseLeases(ids, owner, Long.MAX_VALUE, null);
    }

    public int releaseLeases(Collection<Long> ids, String owner, long deadlineNanos, LongSupplier clock) {
        if (ids == null || ids.isEmpty() || owner == null || owner.isBlank()) {
            return 0;
        }
        String placeholders = String.join(", ", Collections.nCopies(ids.size(), "?"));
        String sql = """
                UPDATE asset_index_revoke_outbox
                SET lease_owner = NULL,
                    lease_expires_at = NULL,
                    updated_at = now()
                WHERE id IN (%s)
                  AND status = 'PENDING'
                  AND lease_owner = ?
                """.formatted(placeholders);
        List<Object> params = new ArrayList<>(ids.size() + 1);
        params.addAll(ids);
        params.add(owner);
        Integer updated = executeBounded(deadlineNanos, clock, () -> jdbc.update(sql, params.toArray()));
        return updated != null ? updated : 0;
    }

    /** 현재 즉시 선점 가능한 만기 PENDING revoke 항목이 남아 있는지 확인한다. */
    public boolean hasDuePending() {
        return hasDuePending(Long.MAX_VALUE, null);
    }

    public boolean hasDuePending(long deadlineNanos, LongSupplier clock) {
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock, () -> jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM asset_index_revoke_outbox
                    WHERE status = 'PENDING'
                      AND next_attempt_at <= now()
                      AND (lease_expires_at IS NULL OR lease_expires_at <= now())
                )
                """, Boolean.class)));
    }

    /**
     * 일시적 장애(Brain 5xx/timeout/네트워크/인증 일시 불가 등):
     * {@code FAILED}로 고착시키지 않고 상한 백오프 뒤 계속 재시도 가능({@code PENDING})하게 유지한다.
     */
    public boolean recordTransientFailure(long id, String owner, String errorCode, Duration backoff) {
        return recordTransientFailure(id, owner, errorCode, backoff, Long.MAX_VALUE, null);
    }

    public boolean recordTransientFailure(
            long id, String owner, String errorCode, Duration backoff, long deadlineNanos, LongSupplier clock) {
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock, () -> jdbc.update("""
                UPDATE asset_index_revoke_outbox
                SET attempt_count = attempt_count + 1,
                    next_attempt_at = now() + make_interval(secs => ?),
                    lease_owner = NULL,
                    lease_expires_at = NULL,
                    last_error = ?,
                    updated_at = now()
                WHERE id = ?
                  AND status = 'PENDING'
                  AND lease_owner = ?
                """,
                seconds(backoff),
                truncateError(errorCode),
                id,
                owner) == 1));
    }

    /**
     * 비재시도 영구 오류(400/401/403/계약 위반 등):
     * 제한 횟수 소진 시 {@code FAILED}로 전이해 관측 가능하게 남기며, {@link #requeueFailed(long)}로 재실행할 수 있다.
     */
    public boolean recordPermanentFailure(long id, String owner, String errorCode, Duration backoff, int maxAttempts) {
        return recordPermanentFailure(id, owner, errorCode, backoff, maxAttempts, Long.MAX_VALUE, null);
    }

    public boolean recordPermanentFailure(
            long id, String owner, String errorCode, Duration backoff, int maxAttempts,
            long deadlineNanos, LongSupplier clock) {
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock, () -> jdbc.update("""
                UPDATE asset_index_revoke_outbox
                SET status = CASE WHEN attempt_count + 1 >= ? THEN 'FAILED' ELSE 'PENDING' END,
                    attempt_count = attempt_count + 1,
                    next_attempt_at = now() + make_interval(secs => ?),
                    lease_owner = NULL,
                    lease_expires_at = NULL,
                    last_error = ?,
                    updated_at = now()
                WHERE id = ?
                  AND status = 'PENDING'
                  AND lease_owner = ?
                """,
                Math.max(1, maxAttempts),
                seconds(backoff),
                truncateError(errorCode),
                id,
                owner) == 1));
    }

    /** 운영 복구용: FAILED로 남긴 revoke 항목을 즉시 재시도 가능(PENDING) 상태로 되돌린다. */
    public boolean requeueFailed(long id) {
        return jdbc.update("""
                UPDATE asset_index_revoke_outbox
                SET status = 'PENDING',
                    attempt_count = 0,
                    next_attempt_at = now(),
                    lease_owner = NULL,
                    lease_expires_at = NULL,
                    updated_at = now()
                WHERE id = ?
                  AND status = 'FAILED'
                """, id) == 1;
    }

    public int requeueAllFailed() {
        return jdbc.update("""
                UPDATE asset_index_revoke_outbox
                SET status = 'PENDING',
                    attempt_count = 0,
                    next_attempt_at = now(),
                    lease_owner = NULL,
                    lease_expires_at = NULL,
                    updated_at = now()
                WHERE status = 'FAILED'
                """);
    }

    private static RevokeOutboxEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new RevokeOutboxEntry(
                rs.getLong("id"),
                rs.getLong("note_id"),
                rs.getLong("asset_id"),
                rs.getObject("job_id", UUID.class),
                rs.getString("reason"),
                rs.getString("status"),
                rs.getInt("attempt_count"),
                rs.getString("lease_owner"));
    }

    private static double seconds(Duration duration) {
        return Math.max(0.001d, duration.toMillis() / 1000.0d);
    }

    private static String truncateError(String error) {
        if (error == null || error.isBlank()) {
            return null;
        }
        String trimmed = error.trim();
        return trimmed.length() <= 128 ? trimmed : trimmed.substring(0, 128);
    }
}
