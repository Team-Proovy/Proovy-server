package com.proovy.domain.asset.index;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.global.maintenance.DbDeadlineSupport;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 * {@code asset_index_jobs} 영속 저장소.
 * <p>
 * 모든 lease/재시도 시각은 DB {@code now()}로 비교하고, 워커의 모든 상태 전이는
 * {@code (job_id, status='RUNNING', fence_token, lease_owner)}로 펜싱한다.
 */
@Repository
public class AssetIndexJobStore {

    private static final String SELECT_COLUMNS = """
            job_id, note_id, asset_id, user_id, sha256, extraction_version, total_pages,
            status, next_page, processed_pages, indexed_pages, succeeded_pages, limited_pages, failed_pages,
            attempt, batch_retry_count, max_batch_retries,
            fence_token, lease_owner, lease_expires_at, last_error_code, created_at, updated_at
            """;

    private static final String ENQUEUE_SQL = """
            INSERT INTO asset_index_jobs (
                job_id, note_id, asset_id, user_id, sha256, extraction_version, total_pages,
                status, next_page, max_batch_retries, next_attempt_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', 1, ?, now())
            ON CONFLICT (asset_id, sha256, extraction_version)
                WHERE status IN ('PENDING', 'RUNNING')
            DO NOTHING
            RETURNING job_id
            """;

    private static final String CLAIM_NEXT_SQL = """
            WITH picked AS (
                SELECT job_id
                FROM asset_index_jobs
                WHERE (status = 'PENDING' AND next_attempt_at <= now())
                   OR (status = 'RUNNING' AND lease_expires_at <= now())
                ORDER BY COALESCE(next_attempt_at, created_at), created_at, job_id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
            )
            UPDATE asset_index_jobs j
            SET status = 'RUNNING',
                attempt = j.attempt + 1,
                fence_token = ?,
                lease_owner = ?,
                lease_expires_at = now() + make_interval(secs => ?),
                heartbeat_at = now(),
                started_at = COALESCE(j.started_at, now()),
                updated_at = now()
            FROM picked
            WHERE j.job_id = picked.job_id
            RETURNING j.job_id, j.note_id, j.asset_id, j.user_id, j.sha256, j.extraction_version, j.total_pages,
                      j.status, j.next_page, j.processed_pages, j.indexed_pages, j.succeeded_pages,
                      j.limited_pages, j.failed_pages, j.attempt, j.batch_retry_count, j.max_batch_retries,
                      j.fence_token, j.lease_owner, j.lease_expires_at, j.last_error_code,
                      j.created_at, j.updated_at
            """;

    private static final String RENEW_LEASE_SQL = """
            UPDATE asset_index_jobs
            SET lease_expires_at = now() + make_interval(secs => ?),
                heartbeat_at = now(),
                updated_at = now()
            WHERE job_id = ?
              AND status = 'RUNNING'
              AND fence_token = ?
              AND lease_owner = ?
            """;

    private static final String RECORD_PROGRESS_RUNNING_SQL = """
            UPDATE asset_index_jobs
            SET next_page = ?,
                processed_pages = ?,
                indexed_pages = ?,
                succeeded_pages = ?,
                limited_pages = ?,
                failed_pages = ?,
                batch_retry_count = 0,
                last_error_code = NULL,
                lease_expires_at = now() + make_interval(secs => ?),
                heartbeat_at = now(),
                updated_at = now()
            WHERE job_id = ?
              AND status = 'RUNNING'
              AND fence_token = ?
              AND lease_owner = ?
            """;

    private static final String RECORD_PROGRESS_TERMINAL_SQL = """
            UPDATE asset_index_jobs
            SET status = ?,
                next_page = ?,
                processed_pages = ?,
                indexed_pages = ?,
                succeeded_pages = ?,
                limited_pages = ?,
                failed_pages = ?,
                batch_retry_count = 0,
                last_error_code = NULL,
                fence_token = NULL,
                lease_owner = NULL,
                lease_expires_at = NULL,
                completed_at = now(),
                updated_at = now()
            WHERE job_id = ?
              AND status = 'RUNNING'
              AND fence_token = ?
              AND lease_owner = ?
            """;

    private static final String RECORD_RETRY_OR_FAIL_SQL = """
            UPDATE asset_index_jobs
            SET status = CASE WHEN batch_retry_count + 1 > max_batch_retries THEN 'FAILED' ELSE 'PENDING' END,
                batch_retry_count = batch_retry_count + 1,
                next_attempt_at = CASE WHEN batch_retry_count + 1 > max_batch_retries
                                       THEN next_attempt_at
                                       ELSE now() + make_interval(secs => ?) END,
                completed_at = CASE WHEN batch_retry_count + 1 > max_batch_retries THEN now() ELSE completed_at END,
                last_error_code = ?,
                fence_token = NULL,
                lease_owner = NULL,
                lease_expires_at = NULL,
                updated_at = now()
            WHERE job_id = ?
              AND status = 'RUNNING'
              AND fence_token = ?
              AND lease_owner = ?
            """;

    private static final String MARK_TERMINAL_FAILURE_SQL = """
            UPDATE asset_index_jobs
            SET status = 'FAILED',
                last_error_code = ?,
                fence_token = NULL,
                lease_owner = NULL,
                lease_expires_at = NULL,
                completed_at = now(),
                updated_at = now()
            WHERE job_id = ?
              AND status = 'RUNNING'
              AND fence_token = ?
              AND lease_owner = ?
            """;

    private static final String MARK_CANCELED_IF_OWNED_SQL = """
            UPDATE asset_index_jobs
            SET status = 'CANCELED',
                last_error_code = ?,
                fence_token = NULL,
                lease_owner = NULL,
                lease_expires_at = NULL,
                canceled_at = now(),
                updated_at = now()
            WHERE job_id = ?
              AND status = 'RUNNING'
              AND fence_token = ?
              AND lease_owner = ?
              AND lease_expires_at > now()
            """;

    private static final RowMapper<AssetIndexJob> ROW_MAPPER = AssetIndexJobStore::mapRow;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate boundedTx;

    public AssetIndexJobStore(JdbcTemplate jdbc) {
        this(jdbc, (PlatformTransactionManager) null);
    }

    @Autowired
    public AssetIndexJobStore(JdbcTemplate jdbc, ObjectProvider<PlatformTransactionManager> txManagerProvider) {
        this(jdbc, txManagerProvider != null ? txManagerProvider.getIfAvailable() : null);
    }

    AssetIndexJobStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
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

    /**
     * 확정된 {@code NOTE_ASSET} PDF에 대해서만 현재 트랜잭션 안에서 영속 색인 job을 등록한다.
     * {@code TURN_ATTACHMENT}와 이미지에는 job을 만들지 않는다.
     */
    public Optional<UUID> enqueueIfNoteAssetPdf(Asset asset, String extractionVersion, int maxBatchRetries) {
        if (asset == null
                || asset.getId() == null
                || asset.getStatus() != AssetStatus.ACTIVE
                || asset.getPurpose() != AssetPurpose.NOTE_ASSET
                || !"application/pdf".equals(asset.getMimeType())
                || asset.getSha256() == null
                || asset.getPageCount() == null
                || asset.getPageCount() < 1) {
            return Optional.empty();
        }
        UUID jobId = UUID.randomUUID();
        List<UUID> inserted = jdbc.query(
                ENQUEUE_SQL,
                (rs, rowNum) -> rs.getObject("job_id", UUID.class),
                jobId,
                asset.getNoteId(),
                asset.getId(),
                asset.getUserId(),
                asset.getSha256(),
                extractionVersion,
                asset.getPageCount(),
                Math.max(0, maxBatchRetries));
        return inserted.stream().findFirst();
    }

    /** 가장 오래된 실행 가능 PENDING job 또는 lease 만료된 RUNNING job 하나를 펜싱 claim한다. */
    public Optional<AssetIndexJob> claimNext(String owner, String fenceToken, Duration leaseTtl) {
        return claimNext(owner, fenceToken, leaseTtl, Long.MAX_VALUE, null);
    }

    public Optional<AssetIndexJob> claimNext(
            String owner, String fenceToken, Duration leaseTtl, long deadlineNanos, LongSupplier clock) {
        return executeBounded(deadlineNanos, clock, () -> {
            List<AssetIndexJob> claimed = jdbc.query(
                    CLAIM_NEXT_SQL,
                    ROW_MAPPER,
                    fenceToken,
                    owner,
                    seconds(leaseTtl));
            return claimed.stream().findFirst();
        });
    }

    public boolean renewLease(UUID jobId, String fenceToken, String owner, Duration leaseTtl) {
        return renewLease(jobId, fenceToken, owner, leaseTtl, Long.MAX_VALUE, null);
    }

    public boolean renewLease(
            UUID jobId, String fenceToken, String owner, Duration leaseTtl, long deadlineNanos, LongSupplier clock) {
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock,
                () -> jdbc.update(RENEW_LEASE_SQL, seconds(leaseTtl), jobId, fenceToken, owner) == 1));
    }

    /**
     * 배치 결과를 현재 펜스 소유자에게만 반영한다.
     * 이미 취소됐거나 다른 워커가 takeover했으면 false를 반환한다.
     */
    public boolean recordBatchProgress(
            UUID jobId,
            String fenceToken,
            String owner,
            int nextPage,
            int processedPages,
            int indexedPages,
            int succeededPages,
            int limitedPages,
            int failedPages,
            AssetIndexJobStatus nextStatus,
            Duration leaseTtl) {
        return recordBatchProgress(jobId, fenceToken, owner, nextPage, processedPages, indexedPages,
                succeededPages, limitedPages, failedPages, nextStatus, leaseTtl, Long.MAX_VALUE, null);
    }

    public boolean recordBatchProgress(
            UUID jobId,
            String fenceToken,
            String owner,
            int nextPage,
            int processedPages,
            int indexedPages,
            int succeededPages,
            int limitedPages,
            int failedPages,
            AssetIndexJobStatus nextStatus,
            Duration leaseTtl,
            long deadlineNanos,
            LongSupplier clock) {
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock, () -> {
            if (nextStatus.isTerminal()) {
                return jdbc.update(
                        RECORD_PROGRESS_TERMINAL_SQL,
                        nextStatus.name(),
                        nextPage,
                        processedPages,
                        indexedPages,
                        succeededPages,
                        limitedPages,
                        failedPages,
                        jobId,
                        fenceToken,
                        owner) == 1;
            }
            return jdbc.update(
                    RECORD_PROGRESS_RUNNING_SQL,
                    nextPage,
                    processedPages,
                    indexedPages,
                    succeededPages,
                    limitedPages,
                    failedPages,
                    seconds(leaseTtl),
                    jobId,
                    fenceToken,
                    owner) == 1;
        }));
    }

    /** 재시도 가능한 배치 오류 기록. 한도 초과 시 같은 문장에서 FAILED로 전이한다. */
    public boolean recordRetryableFailure(
            UUID jobId, String fenceToken, String owner, String errorCode, Duration backoff) {
        return recordRetryableFailure(jobId, fenceToken, owner, errorCode, backoff, Long.MAX_VALUE, null);
    }

    public boolean recordRetryableFailure(
            UUID jobId, String fenceToken, String owner, String errorCode, Duration backoff,
            long deadlineNanos, LongSupplier clock) {
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock, () -> jdbc.update(
                RECORD_RETRY_OR_FAIL_SQL,
                seconds(backoff),
                truncateError(errorCode),
                jobId,
                fenceToken,
                owner) == 1));
    }

    public boolean markTerminalFailure(UUID jobId, String fenceToken, String owner, String errorCode) {
        return markTerminalFailure(jobId, fenceToken, owner, errorCode, Long.MAX_VALUE, null);
    }

    public boolean markTerminalFailure(
            UUID jobId, String fenceToken, String owner, String errorCode, long deadlineNanos, LongSupplier clock) {
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock, () -> jdbc.update(
                MARK_TERMINAL_FAILURE_SQL,
                truncateError(errorCode),
                jobId,
                fenceToken,
                owner) == 1));
    }

    public boolean markCanceledIfOwned(UUID jobId, String fenceToken, String owner, String errorCode) {
        return markCanceledIfOwned(jobId, fenceToken, owner, errorCode, Long.MAX_VALUE, null);
    }

    public boolean markCanceledIfOwned(
            UUID jobId, String fenceToken, String owner, String errorCode, long deadlineNanos, LongSupplier clock) {
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock, () -> jdbc.update(
                MARK_CANCELED_IF_OWNED_SQL,
                truncateError(errorCode),
                jobId,
                fenceToken,
                owner) == 1));
    }

    /**
     * 유한 예산(유지보수 Job 등)에서 남은 페이지를 다음 실행·워커가 즉시 이어받을 수 있도록
     * 현재 펜스를 유지한 채 lease만 반납하고 {@code PENDING}(즉시 실행 가능)으로 되돌린다.
     * 이미 취소되거나 다른 워커가 takeover한 경우 0 rows로 무시된다.
     */
    public boolean releaseLeaseForContinuation(UUID jobId, String fenceToken, String owner) {
        return releaseLeaseForContinuation(jobId, fenceToken, owner, Duration.ZERO, Long.MAX_VALUE, null);
    }

    public boolean releaseLeaseForContinuation(
            UUID jobId, String fenceToken, String owner, long deadlineNanos, LongSupplier clock) {
        return releaseLeaseForContinuation(jobId, fenceToken, owner, Duration.ZERO, deadlineNanos, clock);
    }

    /**
     * 유한 예산에서 lease를 반납하고 {@code PENDING}으로 되돌린다.
     * {@code deferDelay > 0}이면 {@code next_attempt_at}을 뒤로 미뤄 반복 지연 job이 후속 job을 굶기지 않게 한다.
     * {@code batch_retry_count}는 증가시키지 않는다.
     */
    public boolean releaseLeaseForContinuation(
            UUID jobId, String fenceToken, String owner, Duration deferDelay, long deadlineNanos, LongSupplier clock) {
        double deferSecs = (deferDelay != null && !deferDelay.isNegative() && !deferDelay.isZero())
                ? seconds(deferDelay)
                : 0.0d;
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock, () -> jdbc.update("""
                UPDATE asset_index_jobs
                SET status = 'PENDING',
                    lease_owner = NULL,
                    lease_expires_at = NULL,
                    next_attempt_at = now() + make_interval(secs => ?),
                    updated_at = now()
                WHERE job_id = ?
                  AND status = 'RUNNING'
                  AND fence_token = ?
                  AND lease_owner = ?
                """, deferSecs, jobId, fenceToken, owner) == 1));
    }

    /** 현재 즉시 선점 가능한(PENDING 만기 또는 lease 만료 RUNNING) job이 남아 있는지 확인한다. */
    public boolean hasClaimableWork() {
        return hasClaimableWork(Long.MAX_VALUE, null);
    }

    public boolean hasClaimableWork(long deadlineNanos, LongSupplier clock) {
        return Boolean.TRUE.equals(executeBounded(deadlineNanos, clock, () -> jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM asset_index_jobs
                    WHERE (status = 'PENDING' AND next_attempt_at <= now())
                       OR (status = 'RUNNING' AND (lease_expires_at IS NULL OR lease_expires_at <= now()))
                )
                """, Boolean.class)));
    }

    /** 자산 삭제 트랜잭션 안에서 진행 중(PENDING/RUNNING) job을 즉시 취소하고 lease/fence를 제거한다. */
    public int cancelActiveJobsForAssets(Collection<Long> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) {
            return 0;
        }
        String placeholders = String.join(", ", Collections.nCopies(assetIds.size(), "?"));
        String sql = """
                UPDATE asset_index_jobs
                SET status = 'CANCELED',
                    last_error_code = 'asset_deleted',
                    fence_token = NULL,
                    lease_owner = NULL,
                    lease_expires_at = NULL,
                    canceled_at = now(),
                    updated_at = now()
                WHERE asset_id IN (%s)
                  AND status IN ('PENDING', 'RUNNING')
                """.formatted(placeholders);
        return jdbc.update(sql, assetIds.toArray());
    }

    public Optional<AssetIndexJob> findById(UUID jobId) {
        List<AssetIndexJob> rows = jdbc.query(
                "SELECT " + SELECT_COLUMNS + " FROM asset_index_jobs WHERE job_id = ?",
                ROW_MAPPER,
                jobId);
        return rows.stream().findFirst();
    }

    public Optional<AssetIndexStatusView> findLatestStatusForAsset(long assetId, String extractionVersion) {
        Map<Long, AssetIndexStatusView> map = findLatestStatusesForAssets(List.of(assetId), extractionVersion);
        return Optional.ofNullable(map.get(assetId));
    }

    /**
     * 여러 자산의 최신 색인 상태를 한 쿼리로 조회한다(N+1 방지).
     * 자산의 현재 {@code sha256}과 일치하는 {@code extraction_version} job만 반영한다.
     */
    public Map<Long, AssetIndexStatusView> findLatestStatusesForAssets(
            Collection<Long> assetIds, String extractionVersion) {
        if (assetIds == null || assetIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(", ", Collections.nCopies(assetIds.size(), "?"));
        String sql = """
                SELECT DISTINCT ON (j.asset_id)
                       j.asset_id, j.status, j.indexed_pages, j.total_pages
                FROM asset_index_jobs j
                JOIN assets a ON a.id = j.asset_id AND a.sha256 = j.sha256
                WHERE j.asset_id IN (%s)
                  AND j.extraction_version = ?
                ORDER BY j.asset_id, j.created_at DESC, j.job_id DESC
                """.formatted(placeholders);

        Object[] params = new Object[assetIds.size() + 1];
        int i = 0;
        for (Long id : assetIds) {
            params[i++] = id;
        }
        params[i] = extractionVersion;

        Map<Long, AssetIndexStatusView> result = new LinkedHashMap<>();
        jdbc.query(sql, rs -> {
            long id = rs.getLong("asset_id");
            AssetIndexJobStatus status = AssetIndexJobStatus.fromDb(rs.getString("status"));
            int indexedPages = rs.getInt("indexed_pages");
            int totalPages = rs.getInt("total_pages");
            if (status != null) {
                result.put(id, new AssetIndexStatusView(status.toPublicStatus(), indexedPages, totalPages));
            }
        }, params);
        return result;
    }

    private static AssetIndexJob mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AssetIndexJob(
                rs.getObject("job_id", UUID.class),
                rs.getLong("note_id"),
                rs.getLong("asset_id"),
                rs.getLong("user_id"),
                rs.getString("sha256"),
                rs.getString("extraction_version"),
                rs.getInt("total_pages"),
                AssetIndexJobStatus.fromDb(rs.getString("status")),
                rs.getInt("next_page"),
                rs.getInt("processed_pages"),
                rs.getInt("indexed_pages"),
                rs.getInt("succeeded_pages"),
                rs.getInt("limited_pages"),
                rs.getInt("failed_pages"),
                rs.getInt("attempt"),
                rs.getInt("batch_retry_count"),
                rs.getInt("max_batch_retries"),
                rs.getString("fence_token"),
                rs.getString("lease_owner"),
                toInstant(rs.getTimestamp("lease_expires_at")),
                rs.getString("last_error_code"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static double seconds(Duration duration) {
        return Math.max(0.001d, duration.toMillis() / 1000.0d);
    }

    private static String truncateError(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String trimmed = code.trim();
        return trimmed.length() <= 64 ? trimmed : trimmed.substring(0, 64);
    }
}
