package com.proovy.domain.asset.index;

import com.proovy.global.infra.gcs.GcsDeadlineContext;
import com.proovy.global.infra.gcs.GcsService;
import com.proovy.global.maintenance.DbDeadlineSupport;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * DB 승인 상태(job RUNNING·유효 lease/fence + asset ACTIVE NOTE_ASSET PDF + note ACTIVE + sha256/page_count 일치)를
 * 확인한 뒤에만 job 전용 단기 GET 서명 URL을 발급하는 {@link AssetIndexGrantProvider}.
 * <p>
 * lease 만료/펜스 상실은 {@link GrantOutcome.LeaseLost}로, 유효한 lease 아래 자산·노트가 삭제/비활성인 경우만
 * {@link GrantOutcome.AssetUnavailable}로 분리 반환해 만료된 복구 가능 job이 오취소되지 않게 한다.
 * URL은 DB나 로그에 절대 남기지 않는다.
 */
public class StorageBackedAssetIndexGrantProvider implements AssetIndexGrantProvider {

    private static final String INSPECT_JOB_ASSET_SQL = """
            SELECT (j.status = 'RUNNING'
                    AND j.fence_token = ?
                    AND j.lease_owner = ?
                    AND j.lease_expires_at > now()) AS lease_valid,
                   (a.id IS NOT NULL
                    AND a.status = 'ACTIVE'
                    AND a.purpose = 'NOTE_ASSET'
                    AND a.mime_type = 'application/pdf'
                    AND a.sha256 = j.sha256
                    AND a.page_count = j.total_pages
                    AND n.note_id IS NOT NULL
                    AND n.status = 'ACTIVE') AS asset_valid,
                   a.object_key,
                   a.file_size
            FROM asset_index_jobs j
            LEFT JOIN assets a ON a.id = j.asset_id AND a.note_id = j.note_id AND a.user_id = j.user_id
            LEFT JOIN notes n ON n.note_id = j.note_id AND n.user_id = j.user_id
            WHERE j.job_id = ?
            """;

    private record InspectionRow(boolean leaseValid, boolean assetValid, String objectKey, Long fileSize) {
    }

    private final JdbcTemplate jdbc;
    private final GcsService gcsService;
    private final int grantTtlMinutes;
    private final TransactionTemplate readOnlyTx;

    public StorageBackedAssetIndexGrantProvider(JdbcTemplate jdbc, GcsService gcsService, int grantTtlMinutes) {
        this(jdbc, gcsService, grantTtlMinutes, null);
    }

    public StorageBackedAssetIndexGrantProvider(
            JdbcTemplate jdbc,
            GcsService gcsService,
            int grantTtlMinutes,
            PlatformTransactionManager transactionManager) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.gcsService = Objects.requireNonNull(gcsService, "gcsService");
        if (grantTtlMinutes <= 0) {
            throw new IllegalArgumentException("grantTtlMinutes must be positive");
        }
        this.grantTtlMinutes = grantTtlMinutes;
        if (transactionManager != null) {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tx.setReadOnly(true);
            this.readOnlyTx = tx;
        } else {
            this.readOnlyTx = null;
        }
    }

    @Override
    public GrantOutcome resolveGrantFor(AssetIndexJob job) {
        return resolveGrantFor(job, Long.MAX_VALUE, null);
    }

    @Override
    public GrantOutcome resolveGrantFor(AssetIndexJob job, long deadlineNanos, LongSupplier nanoTimeSupplier) {
        if (job == null || job.fenceToken() == null || job.leaseOwner() == null) {
            return new GrantOutcome.LeaseLost();
        }
        LongSupplier clock = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
        List<InspectionRow> rows;
        if (DbDeadlineSupport.isBounded(deadlineNanos)) {
            DbDeadlineSupport.requireRemainingMs(deadlineNanos, clock, DbDeadlineSupport.MAX_SINGLE_STATEMENT_TIMEOUT_MS);
            if (readOnlyTx != null) {
                rows = readOnlyTx.execute(status -> {
                    DbDeadlineSupport.applyToJdbc(
                            jdbc, deadlineNanos, clock, DbDeadlineSupport.MAX_SINGLE_STATEMENT_TIMEOUT_MS);
                    return queryInspectionRows(job);
                });
            } else {
                rows = queryInspectionRows(job);
            }
        } else {
            rows = queryInspectionRows(job);
        }
        if (rows == null || rows.isEmpty()) {
            return new GrantOutcome.LeaseLost();
        }
        InspectionRow row = rows.getFirst();
        if (!row.leaseValid()) {
            return new GrantOutcome.LeaseLost();
        }
        if (!row.assetValid() || row.objectKey() == null || row.objectKey().isBlank()) {
            return new GrantOutcome.AssetUnavailable();
        }
        if (DbDeadlineSupport.isBounded(deadlineNanos)) {
            DbDeadlineSupport.requireRemainingMs(deadlineNanos, clock, DbDeadlineSupport.MAX_SINGLE_STATEMENT_TIMEOUT_MS);
        }
        String readUrl;
        try (GcsDeadlineContext.Scope ignored = GcsDeadlineContext.scope(deadlineNanos, clock)) {
            readUrl = gcsService.generatePresignedReadUrl(row.objectKey(), grantTtlMinutes);
        }
        if (readUrl == null || readUrl.isBlank()) {
            throw new IllegalStateException("GCS signed read URL returned blank");
        }
        return new GrantOutcome.Issued(new JobAssetGrant(readUrl, row.fileSize()));
    }

    private List<InspectionRow> queryInspectionRows(AssetIndexJob job) {
        return jdbc.query(
                INSPECT_JOB_ASSET_SQL,
                (rs, rowNum) -> {
                    long size = rs.getLong("file_size");
                    return new InspectionRow(
                            rs.getBoolean("lease_valid"),
                            rs.getBoolean("asset_valid"),
                            rs.getString("object_key"),
                            rs.wasNull() ? null : size);
                },
                job.fenceToken(),
                job.leaseOwner(),
                job.jobId());
    }
}
