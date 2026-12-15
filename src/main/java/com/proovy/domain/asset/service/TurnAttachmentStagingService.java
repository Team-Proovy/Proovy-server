package com.proovy.domain.asset.service;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.run.snapshot.RunSnapshotProperties;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.maintenance.DbDeadlineSupport;
import com.proovy.global.response.ErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code TURN_ATTACHMENT} 확정 업로드에 불투명 UUID {@code attachment_id}를 발급하고,
 * run 접수 시 해당 사용자·노트·턴(USER 메시지)에 원자적으로 귀속시키며 만료 미귀속 건을 정리한다.
 */
@Slf4j
@Service
public class TurnAttachmentStagingService {

    private static final Duration DEFAULT_STAGING_TTL = Duration.ofHours(24);
    private static final int MAX_DISPLAY_LABEL_CODE_POINTS = 200;
    private static final int CLEANUP_BATCH_SIZE = 100;

    private final JdbcTemplate jdbc;
    private final RunSnapshotProperties snapshotProperties;
    private final AssetRepository assetRepository;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    public TurnAttachmentStagingService(
            JdbcTemplate jdbc,
            RunSnapshotProperties snapshotProperties,
            AssetRepository assetRepository,
            PlatformTransactionManager transactionManager) {
        this(jdbc, snapshotProperties, assetRepository, transactionManager, Clock.systemUTC());
    }

    TurnAttachmentStagingService(
            JdbcTemplate jdbc,
            RunSnapshotProperties snapshotProperties,
            AssetRepository assetRepository,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.jdbc = jdbc;
        this.snapshotProperties = snapshotProperties;
        this.assetRepository = assetRepository;
        this.transactionManager = transactionManager;
        this.clock = clock;
    }

    /**
     * 확정된 {@code TURN_ATTACHMENT} 자산에 대한 불투명 UUID {@code attachment_id}를 생성하거나 기존 미사용 값을 반환한다.
     */
    public UUID createOrGetForConfirmedTurnAttachment(Asset asset) {
        if (asset.getPurpose() != AssetPurpose.TURN_ATTACHMENT || asset.getStatus() != AssetStatus.ACTIVE) {
            return null;
        }
        Optional<UUID> existing = findUsableAttachmentId(asset.getId());
        if (existing.isPresent()) {
            return existing.get();
        }
        boolean alreadyExists = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM turn_attachment_staging WHERE asset_id = ?)",
                Boolean.class, asset.getId()));
        if (alreadyExists) {
            return null;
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

    /**
     * 현재 귀속 가능(미귀속·미만료)한 {@code attachment_id}만 반환한다.
     */
    public Optional<UUID> findUsableAttachmentId(long assetId) {
        Timestamp now = Timestamp.from(clock.instant());
        List<UUID> ids = jdbc.query("""
                SELECT attachment_id FROM turn_attachment_staging
                WHERE asset_id = ?
                  AND bound_run_id IS NULL
                  AND bound_at IS NULL
                  AND expires_at > ?
                """,
                (rs, rowNum) -> rs.getObject("attachment_id", UUID.class),
                assetId, now);
        return ids.isEmpty() ? Optional.empty() : Optional.ofNullable(ids.getFirst());
    }

    /**
     * 사전 커밋 wake 예약 전(큐 호출 전) 읽기 전용 첨부 귀속 가능 여부 검사.
     * {@link #bindToRun}과 동일한 소유자·노트·미귀속·미만료·ACTIVE TURN_ATTACHMENT 조건을 검사해 부적격 요청의 큐 생성을 막는다.
     */
    public void requireBindableReadOnly(long userId, long noteId, List<UUID> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return;
        }
        for (UUID attachmentId : attachmentIds) {
            Boolean bindable = jdbc.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1
                        FROM turn_attachment_staging s
                        JOIN assets a ON s.asset_id = a.id
                        WHERE s.attachment_id = ?
                          AND s.user_id = ?
                          AND s.note_id = ?
                          AND s.bound_run_id IS NULL
                          AND s.bound_at IS NULL
                          AND s.expires_at > clock_timestamp()
                          AND a.user_id = ?
                          AND a.note_id = ?
                          AND a.status = 'ACTIVE'
                          AND a.purpose = 'TURN_ATTACHMENT'
                    )
                    """, Boolean.class, attachmentId, userId, noteId, userId, noteId);
            if (!Boolean.TRUE.equals(bindable)) {
                throw new BusinessException(ErrorCode.RUN4221);
            }
        }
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
                      AND s.bound_at IS NULL
                      AND s.expires_at > ?
                      AND a.user_id = ?
                      AND a.note_id = ?
                      AND a.status = 'ACTIVE'
                      AND a.purpose = 'TURN_ATTACHMENT'
                    RETURNING s.asset_id, s.object_key, s.thumbnail_object_key, s.sha256, s.mime_type, s.byte_size,
                              s.page_count, s.pixel_width, s.pixel_height, s.pixel_count,
                              s.upload_policy_version, s.page_understanding_version,
                              s.image_normalization_version, s.display_label
                    """,
                    (rs, rowNum) -> {
                        long rawPixelCount = rs.getLong("pixel_count");
                        Long pixelCount = rs.wasNull() ? null : rawPixelCount;
                        return new BoundStagingRow(
                                rs.getLong("asset_id"),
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
                throw new BusinessException(ErrorCode.RUN4221);
            }
            BoundStagingRow row = bound.getFirst();
            jdbc.update("""
                    INSERT INTO turn_attachments (
                        attachment_id, note_id, source_message_id, source_message_role, attachment_index,
                        source_asset_id, object_key, thumbnail_object_key, sha256, mime_type, byte_size,
                        page_count, pixel_width, pixel_height, pixel_count,
                        upload_policy_version, page_understanding_version, image_normalization_version,
                        display_label, created_at
                    ) VALUES (?, ?, ?, 'USER', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    attachmentId, noteId, userMessageId, index, row.assetId(),
                    row.objectKey(), row.thumbnailObjectKey(), row.sha256(), row.mimeType(), row.byteSize(),
                    row.pageCount(), row.pixelWidth(), row.pixelHeight(), row.pixelCount(),
                    row.uploadPolicyVersion(), row.pageUnderstandingVersion(), row.imageNormalizationVersion(),
                    row.displayLabel(), nowTs);
        }
    }

    public record ExpiredCleanupResult(int cleaned, boolean deferred) {
    }

    /**
     * 24시간 TTL이 지난 미귀속 {@code turn_attachment_staging}을 Note 잠금으로 직렬화해 정리하고
     * 자산 삭제와 영속 cleanup outbox 등록을 한 트랜잭션에서 수행한다. 이미 귀속된 건은 제외한다.
     */
    public int cleanupExpiredUnboundAttachments(StorageCleanupOutboxService outboxService) {
        return cleanupExpiredUnboundAttachmentsBounded(
                outboxService, CLEANUP_BATCH_SIZE, Long.MAX_VALUE, null).cleaned();
    }

    public ExpiredCleanupResult cleanupExpiredUnboundAttachmentsBounded(
            StorageCleanupOutboxService outboxService,
            int batchSize,
            long deadlineNanos,
            LongSupplier nanoTimeSupplier) {
        int boundedBatch = Math.max(1, batchSize);
        if (DbDeadlineSupport.isExpired(deadlineNanos, nanoTimeSupplier)) {
            return new ExpiredCleanupResult(0, true);
        }
        Timestamp cutoff = Timestamp.from(clock.instant());
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        List<ExpiredCandidate> candidates;
        try {
            candidates = DbDeadlineSupport.isBounded(deadlineNanos)
                    ? template.execute(status -> {
                        applyCleanupDeadline(deadlineNanos, nanoTimeSupplier);
                        return findExpiredCandidates(cutoff, boundedBatch + 1);
                    })
                    : findExpiredCandidates(cutoff, boundedBatch + 1);
        } catch (RuntimeException failure) {
            if (DbDeadlineSupport.isBudgetExhaustion(failure, deadlineNanos, nanoTimeSupplier)) {
                return new ExpiredCleanupResult(0, true);
            }
            throw failure;
        }
        if (candidates.isEmpty()) {
            return new ExpiredCleanupResult(0, false);
        }
        boolean hasMore = candidates.size() > boundedBatch;
        List<ExpiredCandidate> slice = hasMore ? candidates.subList(0, boundedBatch) : candidates;
        int cleaned = 0;
        boolean deferred = hasMore;
        for (ExpiredCandidate candidate : slice) {
            if (DbDeadlineSupport.isExpired(deadlineNanos, nanoTimeSupplier)) {
                deferred = true;
                break;
            }
            try {
                if (cleanupOneExpiredCandidate(candidate, cutoff, outboxService, template, deadlineNanos, nanoTimeSupplier)) {
                    cleaned++;
                }
            } catch (RuntimeException e) {
                if (DbDeadlineSupport.isBudgetExhaustion(e, deadlineNanos, nanoTimeSupplier)) {
                    deferred = true;
                    break;
                }
                log.warn("[Asset] 만료 미귀속 TURN_ATTACHMENT 정리 실패 - assetId: {}, error: {}",
                        candidate.assetId(), e.getMessage());
            }
        }
        return new ExpiredCleanupResult(cleaned, deferred || DbDeadlineSupport.isExpired(deadlineNanos, nanoTimeSupplier));
    }

    private List<ExpiredCandidate> findExpiredCandidates(Timestamp cutoff, int limit) {
        return jdbc.query("""
                SELECT attachment_id, asset_id, note_id
                FROM turn_attachment_staging
                WHERE bound_run_id IS NULL
                  AND bound_at IS NULL
                  AND expires_at <= ?
                ORDER BY expires_at
                LIMIT ?
                """,
                (rs, rowNum) -> new ExpiredCandidate(
                        rs.getObject("attachment_id", UUID.class),
                        rs.getLong("asset_id"),
                        rs.getLong("note_id")),
                cutoff, limit);
    }

    private void applyCleanupDeadline(long deadlineNanos, LongSupplier clock) {
        if (DbDeadlineSupport.isBounded(deadlineNanos)) {
            DbDeadlineSupport.applyToJdbc(jdbc, deadlineNanos, clock, DbDeadlineSupport.MAX_SINGLE_STATEMENT_TIMEOUT_MS);
        }
    }

    private boolean cleanupOneExpiredCandidate(
            ExpiredCandidate candidate, Timestamp cutoff, StorageCleanupOutboxService outboxService,
            TransactionTemplate template, long deadlineNanos, LongSupplier clock) {
        Boolean deleted = template.execute(status -> {
            // 접수·삭제와 같은 Note 잠금 순서로 직렬화한다.
            applyCleanupDeadline(deadlineNanos, clock);
            List<Long> locked = jdbc.query(
                    "SELECT note_id FROM notes WHERE note_id = ? FOR NO KEY UPDATE",
                    (rs, rowNum) -> rs.getLong(1),
                    candidate.noteId());
            if (locked.isEmpty()) {
                return false;
            }
            applyCleanupDeadline(deadlineNanos, clock);
            Boolean hasDep = jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM run_asset_dependencies WHERE asset_id = ?)",
                    Boolean.class, candidate.assetId());
            if (Boolean.TRUE.equals(hasDep)) {
                return false;
            }
            applyCleanupDeadline(deadlineNanos, clock);
            List<Long> removedAssetIds = jdbc.query("""
                    DELETE FROM turn_attachment_staging
                    WHERE attachment_id = ?
                      AND bound_run_id IS NULL
                      AND bound_at IS NULL
                      AND expires_at <= ?
                    RETURNING asset_id
                    """,
                    (rs, rowNum) -> rs.getLong("asset_id"),
                    candidate.attachmentId(), cutoff);
            if (removedAssetIds.isEmpty()) {
                return false;
            }
            if (entityManager != null) {
                entityManager.clear();
            }
            applyCleanupDeadline(deadlineNanos, clock);
            Optional<Asset> assetOpt = assetRepository.findById(candidate.assetId());
            if (assetOpt.isEmpty()) {
                return true;
            }
            Asset asset = assetOpt.get();
            List<StorageCleanupOutboxService.CleanupTarget> targets = outboxService.collectTargets(List.of(asset));
            applyCleanupDeadline(deadlineNanos, clock);
            assetRepository.delete(asset);
            if (DbDeadlineSupport.isBounded(deadlineNanos)) {
                assetRepository.flush();
                outboxService.enqueueInCurrentTxUntil(targets, deadlineNanos, clock);
            } else {
                outboxService.enqueueAndScheduleAfterCommit(targets);
            }
            return true;
        });
        return Boolean.TRUE.equals(deleted);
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

    private record ExpiredCandidate(UUID attachmentId, long assetId, long noteId) {
    }

    private record BoundStagingRow(
            long assetId,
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
