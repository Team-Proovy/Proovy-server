package com.proovy.domain.asset.index;

import com.proovy.global.infra.gcs.GcsService;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * DB 승인 상태(job RUNNING·유효 lease/fence + asset ACTIVE NOTE_ASSET PDF + note ACTIVE + sha256/page_count 일치)를
 * 확인한 뒤에만 job 전용 단기 GET 서명 URL을 발급하는 {@link AssetIndexGrantProvider}.
 * <p>
 * URL은 DB나 로그에 절대 남기지 않는다.
 */
public class StorageBackedAssetIndexGrantProvider implements AssetIndexGrantProvider {

    private static final String VERIFY_JOB_ASSET_SQL = """
            SELECT a.object_key, a.file_size
            FROM asset_index_jobs j
            JOIN assets a ON a.id = j.asset_id AND a.note_id = j.note_id AND a.user_id = j.user_id
            JOIN notes n ON n.note_id = j.note_id AND n.user_id = j.user_id
            WHERE j.job_id = ?
              AND j.status = 'RUNNING'
              AND j.fence_token = ?
              AND j.lease_owner = ?
              AND j.lease_expires_at > now()
              AND a.status = 'ACTIVE'
              AND a.purpose = 'NOTE_ASSET'
              AND a.mime_type = 'application/pdf'
              AND a.sha256 = j.sha256
              AND a.page_count = j.total_pages
              AND n.status = 'ACTIVE'
            """;

    private record ApprovedAssetObject(String objectKey, Long fileSize) {
    }

    private final JdbcTemplate jdbc;
    private final GcsService gcsService;
    private final int grantTtlMinutes;

    public StorageBackedAssetIndexGrantProvider(JdbcTemplate jdbc, GcsService gcsService, int grantTtlMinutes) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.gcsService = Objects.requireNonNull(gcsService, "gcsService");
        if (grantTtlMinutes <= 0) {
            throw new IllegalArgumentException("grantTtlMinutes must be positive");
        }
        this.grantTtlMinutes = grantTtlMinutes;
    }

    @Override
    public Optional<JobAssetGrant> issueGrantFor(AssetIndexJob job) {
        if (job == null || job.fenceToken() == null || job.leaseOwner() == null) {
            return Optional.empty();
        }
        List<ApprovedAssetObject> rows = jdbc.query(
                VERIFY_JOB_ASSET_SQL,
                (rs, rowNum) -> {
                    long size = rs.getLong("file_size");
                    return new ApprovedAssetObject(rs.getString("object_key"), rs.wasNull() ? null : size);
                },
                job.jobId(),
                job.fenceToken(),
                job.leaseOwner());
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        ApprovedAssetObject approved = rows.getFirst();
        if (approved.objectKey() == null || approved.objectKey().isBlank()) {
            return Optional.empty();
        }
        String readUrl = gcsService.generatePresignedReadUrl(approved.objectKey(), grantTtlMinutes);
        if (readUrl == null || readUrl.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new JobAssetGrant(readUrl, approved.fileSize()));
    }
}
