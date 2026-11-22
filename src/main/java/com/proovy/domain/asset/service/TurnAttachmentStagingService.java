package com.proovy.domain.asset.service;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.run.admission.RunAdmissionRejectedException;
import com.proovy.domain.run.snapshot.RunSnapshotProperties;
import com.proovy.global.response.ErrorCode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * {@code TURN_ATTACHMENT} 확정 업로드에 불투명 UUID {@code attachment_id}를 발급하고,
 * run 접수 시 해당 사용자·노트·턴(USER 메시지)에 원자적으로 귀속시킨다.
 */
@Service
public class TurnAttachmentStagingService {

    private static final Duration DEFAULT_STAGING_TTL = Duration.ofHours(24);
    private static final int MAX_DISPLAY_LABEL_CODE_POINTS = 200;

    private final JdbcTemplate jdbc;
    private final RunSnapshotProperties snapshotProperties;
    private final Clock clock;

    @Autowired
    public TurnAttachmentStagingService(JdbcTemplate jdbc, RunSnapshotProperties snapshotProperties) {
        this(jdbc, snapshotProperties, Clock.systemUTC());
    }

    TurnAttachmentStagingService(JdbcTemplate jdbc, RunSnapshotProperties snapshotProperties, Clock clock) {
        this.jdbc = jdbc;
        this.snapshotProperties = snapshotProperties;
        this.clock = clock;
    }

    /**
     * 확정된 {@code TURN_ATTACHMENT} 자산에 대한 불투명 UUID {@code attachment_id}를 생성하거나 기존 값을 반환한다.
     */
    public UUID createOrGetForConfirmedTurnAttachment(Asset asset) {
        if (asset.getPurpose() != AssetPurpose.TURN_ATTACHMENT || asset.getStatus() != AssetStatus.ACTIVE) {
            return null;
        }
        Optional<UUID> existing = findAttachmentId(asset.getId());
        if (existing.isPresent()) {
            return existing.get();
        }
        UUID attachmentId = UUID.randomUUID();
        Instant now = clock.instant();
        Instant expiresAt = now.plus(DEFAULT_STAGING_TTL);
        RunSnapshotProperties.AssetVersions versions = snapshotProperties.assetVersions();
        jdbc.update("""
                INSERT INTO turn_attachment_staging (
                    attachment_id, asset_id, user_id, note_id, object_key, thumbnail_object_key,
                    sha256, mime_type, byte_size, page_count, pixel_width, pixel_height, pixel_count,
                    upload_policy_version, page_understanding_version, image_normalization_version,
                    display_label, expires_at, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                attachmentId,
                asset.getId(),
                asset.getUserId(),
                asset.getNoteId(),
                asset.getObjectKey(),
                asset.getThumbnailObjectKey(),
                asset.getSha256(),
                asset.getMimeType(),
                asset.getFileSize(),
                asset.getPageCount(),
                asset.getPixelWidth(),
                asset.getPixelHeight(),
                asset.getPixelCount(),
                versions.uploadPolicyVersion(),
                versions.pageUnderstandingVersion(),
                versions.imageNormalizationVersion(),
                clipDisplayLabel(asset.getFileName()),
                Timestamp.from(expiresAt),
                Timestamp.from(now));
        return attachmentId;
    }

    public Optional<UUID> findAttachmentId(long assetId) {
        List<UUID> ids = jdbc.query(
                "SELECT attachment_id FROM turn_attachment_staging WHERE asset_id = ?",
                (rs, rowNum) -> rs.getObject("attachment_id", UUID.class),
                assetId);
        return ids.isEmpty() ? Optional.empty() : Optional.ofNullable(ids.getFirst());
    }

    /**
     * 같은 접수 트랜잭션 안에서 미귀속·미만료 {@code TURN_ATTACHMENT}들을 현재 run/userMessage에 원자적으로 귀속시킨다.
     */
    public void bindToRun(
            UUID runId, UUID userMessageId, long userId, long noteId, List<UUID> attachmentIds, Instant now) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return;
        }
        Timestamp nowTs = Timestamp.from(now);
        for (int index = 0; index < attachmentIds.size(); index++) {
            UUID attachmentId = attachmentIds.get(index);
            List<BoundStagingRow> bound = jdbc.query("""
                    UPDATE turn_attachment_staging s
                    SET bound_run_id = ?, bound_message_id = ?, bound_at = ?
                    FROM assets a
                    WHERE s.asset_id = a.id
                      AND s.attachment_id = ?
                      AND s.user_id = ?
                      AND s.note_id = ?
                      AND s.bound_run_id IS NULL
                      AND s.expires_at > ?
                      AND a.user_id = ?
                      AND a.note_id = ?
                      AND a.status = 'ACTIVE'
                      AND a.purpose = 'TURN_ATTACHMENT'
                    RETURNING s.object_key, s.thumbnail_object_key, s.sha256, s.mime_type, s.byte_size,
                              s.page_count, s.pixel_width, s.pixel_height, s.pixel_count,
                              s.upload_policy_version, s.page_understanding_version,
                              s.image_normalization_version, s.display_label
                    """,
                    (rs, rowNum) -> {
                        long rawPixelCount = rs.getLong("pixel_count");
                        Long pixelCount = rs.wasNull() ? null : rawPixelCount;
                        return new BoundStagingRow(
                                rs.getString("object_key"),
                                rs.getString("thumbnail_object_key"),
                                rs.getString("sha256"),
                                rs.getString("mime_type"),
                                rs.getLong("byte_size"),
                                (Integer) rs.getObject("page_count"),
                                (Integer) rs.getObject("pixel_width"),
                                (Integer) rs.getObject("pixel_height"),
                                pixelCount,
                                rs.getString("upload_policy_version"),
                                rs.getString("page_understanding_version"),
                                rs.getString("image_normalization_version"),
                                rs.getString("display_label"));
                    },
                    runId, userMessageId, nowTs,
                    attachmentId, userId, noteId, nowTs, userId, noteId);
            if (bound.isEmpty()) {
                throw RunAdmissionRejectedException.of(ErrorCode.RUN4221);
            }
            BoundStagingRow row = bound.getFirst();
            jdbc.update("""
                    INSERT INTO turn_attachments (
                        attachment_id, note_id, source_message_id, source_message_role, attachment_index,
                        object_key, thumbnail_object_key, sha256, mime_type, byte_size,
                        page_count, pixel_width, pixel_height, pixel_count,
                        upload_policy_version, page_understanding_version, image_normalization_version,
                        display_label, created_at
                    ) VALUES (?, ?, ?, 'USER', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    attachmentId, noteId, userMessageId, index,
                    row.objectKey(), row.thumbnailObjectKey(), row.sha256(), row.mimeType(), row.byteSize(),
                    row.pageCount(), row.pixelWidth(), row.pixelHeight(), row.pixelCount(),
                    row.uploadPolicyVersion(), row.pageUnderstandingVersion(), row.imageNormalizationVersion(),
                    row.displayLabel(), nowTs);
        }
    }

    private static String clipDisplayLabel(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return null;
        }
        String trimmed = fileName.trim();
        if (trimmed.codePointCount(0, trimmed.length()) <= MAX_DISPLAY_LABEL_CODE_POINTS) {
            return trimmed;
        }
        return trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_DISPLAY_LABEL_CODE_POINTS));
    }

    private record BoundStagingRow(
            String objectKey,
            String thumbnailObjectKey,
            String sha256,
            String mimeType,
            long byteSize,
            Integer pageCount,
            Integer pixelWidth,
            Integer pixelHeight,
            Long pixelCount,
            String uploadPolicyVersion,
            String pageUnderstandingVersion,
            String imageNormalizationVersion,
            String displayLabel) {
    }
}
