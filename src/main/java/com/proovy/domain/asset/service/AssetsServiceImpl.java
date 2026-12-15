package com.proovy.domain.asset.service;

import com.proovy.domain.asset.constant.AllowedMimeType;
import com.proovy.domain.asset.dto.request.UploadUrlRequest;
import com.proovy.domain.asset.dto.response.AssetDetailResponse;
import com.proovy.domain.asset.dto.response.DownloadUrlResponse;
import com.proovy.domain.asset.dto.response.UploadUrlResponse;
import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.index.AssetIndexCoordinationService;
import com.proovy.domain.asset.index.AssetIndexStatusView;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.note.entity.Note;
import com.proovy.domain.note.repository.NoteRepository;
import com.proovy.global.maintenance.DbDeadlineSupport;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.gcs.GcsService;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import com.proovy.global.response.ErrorCode;
import com.proovy.domain.run.admission.RunAssetDeletionGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AssetsServiceImpl implements AssetsService {

    private final AssetRepository assetRepository;
    private final NoteRepository noteRepository;
    private final GcsService s3Service;
    private final ThumbnailService thumbnailService;
    private final RunAssetDeletionGuard runAssetDeletionGuard;
    private final AssetContentValidator assetContentValidator;
    private final StorageCleanupOutboxService storageCleanupOutboxService;
    private final PlatformTransactionManager transactionManager;

    private static final int PRESIGNED_URL_DURATION_MINUTES = 15;
    private static final int PROMOTION_CLAIM_MINUTES = 5;
    private static final int PROMOTION_LATE_WRITE_GRACE_MINUTES = 10;
    private static final int PENDING_CONFIRM_GRACE_MINUTES = 15;
    private static final int OCR_TIMEOUT_MINUTES = 30; // OCR 처리 타임아웃
    private static final int DEFAULT_MAINTENANCE_BATCH_SIZE = 100;
    private static final long DEFAULT_OCR_TIMEOUT_BUDGET_MS = 15_000L;
    public static final long NOTE_STORAGE_LIMIT = 536_870_912L; // 512MB

    private record PromotionSafetyHandle(Long confirmedSafetyOutboxId, Long thumbSafetyOutboxId) {
    }
    private final ApplicationContext applicationContext;

    @PersistenceContext
    private EntityManager entityManager;

    /**
     * Self-injection을 통해 트랜잭션 프록시를 가져옴
     */
    private AssetsService getSelf() {
        return applicationContext.getBean(AssetsService.class);
    }

    private AssetIndexCoordinationService getAssetIndexCoordinationService() {
        if (applicationContext == null) {
            return null;
        }
        var provider = applicationContext.getBeanProvider(AssetIndexCoordinationService.class);
        return provider != null ? provider.getIfAvailable() : null;
    }

    @Override
    @Transactional
    public UploadUrlResponse generateUploadUrl(Long userId, UploadUrlRequest request) {
        AssetPurpose purpose = request.getPurpose() != null ? request.getPurpose() : AssetPurpose.NOTE_ASSET;

        // 1. 파일 형식 검증 (PDF, PNG, JPEG, WEBP 허용)
        validateMimeType(request.getMimeType());

        // 2. 파일 크기 검증 (플랜 차등 없이 형식별 단일 기준: PDF 20MB, 이미지 15MB)
        validateFileSize(request.getFileSize(), request.getMimeType());

        // 3. 파일명 검증
        validateFileName(request.getFileName());

        // 4. 노트 존재 및 권한 검증
        Note note = noteRepository.findById(request.getNoteId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOTE4041));

        if (!note.getUser().getId().equals(userId)) {
            throw new BusinessException(ErrorCode.NOTE4031);
        }

        // Note 행 잠금(FOR NO KEY UPDATE)으로 동일 Note의 동시 발급·확정 간 512MiB 용량 계산/예약을 직렬화한다.
        noteRepository.lockByIdForNoKeyUpdate(request.getNoteId());

        // 5. 스토리지 용량 검증 (NOTE_ASSET만 512MB 노트 저장 용량에 포함; TURN_ATTACHMENT 제외)
        if (purpose == AssetPurpose.NOTE_ASSET) {
            validateStorageCapacity(request.getNoteId(), request.getFileSize());
        }

        // 6. S3 Key 생성
        String s3Key = generateS3Key(userId, request.getNoteId(), request.getFileName());

        // 7. Asset 엔티티 생성 (PENDING 상태)
        LocalDateTime expiresAt = LocalDateTime.now().plusMinutes(PRESIGNED_URL_DURATION_MINUTES);

        Asset asset = Asset.builder()
                .userId(userId)
                .noteId(request.getNoteId())
                .fileName(request.getFileName())
                .fileSize(request.getFileSize())
                .mimeType(request.getMimeType())
                .objectKey(s3Key)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .uploadExpiresAt(expiresAt)
                .purpose(purpose)
                .build();

        Asset savedAsset = assetRepository.save(asset);

        // 8. Presigned URL 생성
        String presignedUrl = s3Service.generatePresignedUploadUrl(
                s3Key,
                request.getMimeType(),
                PRESIGNED_URL_DURATION_MINUTES
        );

        log.info("[Asset] Presigned URL 발급 완료 - assetId: {}, noteId: {}, userId: {}, purpose: {}",
                savedAsset.getId(), request.getNoteId(), userId, purpose);

        return UploadUrlResponse.of(savedAsset.getId(), presignedUrl, expiresAt, purpose);
    }

    private void validateMimeType(String mimeType) {
        if (!AllowedMimeType.isAllowed(mimeType)) {
            throw new BusinessException(ErrorCode.ASSET4001);
        }
    }

    private void validateFileSize(Long fileSize, String mimeType) {
        long maxFileSize = maxBytesForMimeType(mimeType);
        if (fileSize == null || fileSize < 1 || fileSize > maxFileSize) {
            throw new BusinessException(ErrorCode.ASSET4002);
        }
    }

    private static long maxBytesForMimeType(String mimeType) {
        return "application/pdf".equals(mimeType)
                ? AssetContentValidator.PDF_MAX_BYTES
                : AssetContentValidator.IMAGE_MAX_BYTES;
    }

    private static final int MAX_FILE_NAME_LENGTH = 255;

    private void validateFileName(String fileName) {
        if (fileName == null || fileName.trim().length() < 2 || fileName.trim().length() > MAX_FILE_NAME_LENGTH) {
            throw new BusinessException(ErrorCode.ASSET4005);
        }
    }

    private void validateStorageCapacity(Long noteId, Long fileSize) {
        validateStorageCapacity(noteId, fileSize, LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS), null);
    }

    private void validateStorageCapacity(Long noteId, Long fileSize, LocalDateTime referenceTime, Long excludeAssetId) {
        LocalDateTime now = referenceTime != null
                ? referenceTime.truncatedTo(java.time.temporal.ChronoUnit.MICROS)
                : LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        LocalDateTime cutoff = now.minusMinutes(PENDING_CONFIRM_GRACE_MINUTES);
        // Note 잠금 아래 만료된 미확정 PENDING 예약을 먼저 수거해 용량을 반환한다.
        // 확정 진행 중인 자기 행(excludeAssetId)은 수거·행 잠금 대상에서 제외한다.
        expireAbandonedPendingForNoteInCurrentTx(noteId, cutoff, now, excludeAssetId);

        Long uploadedSize = assetRepository.sumFileSizeByNoteIdAndStatus(noteId, AssetStatus.ACTIVE);
        Long pendingSize = assetRepository.sumReservablePendingFileSizeByNoteId(noteId, cutoff, now);
        if (pendingSize == null) {
            pendingSize = assetRepository.sumFileSizeByNoteIdAndStatus(noteId, AssetStatus.PENDING);
        }

        long currentUsage = (uploadedSize != null ? uploadedSize : 0L) + (pendingSize != null ? pendingSize : 0L);

        if (currentUsage + fileSize > NOTE_STORAGE_LIMIT) {
            throw new BusinessException(ErrorCode.STORAGE4005);
        }
    }

    private void expireAbandonedPendingForNoteInCurrentTx(
            Long noteId, LocalDateTime cutoff, LocalDateTime now, Long excludeAssetId) {
        List<Asset> expired = assetRepository.findExpiredPendingByNoteId(noteId, cutoff, now);
        if (expired == null || expired.isEmpty()) {
            return;
        }
        if (excludeAssetId != null) {
            expired = expired.stream()
                    .filter(a -> !excludeAssetId.equals(a.getId()))
                    .toList();
            if (expired.isEmpty()) {
                return;
            }
        }
        List<StorageCleanupOutboxService.CleanupTarget> targets = storageCleanupOutboxService.collectTargets(expired);
        assetRepository.deleteAllInBatch(expired);
        storageCleanupOutboxService.enqueueAndScheduleAfterCommit(targets);
    }

    private static boolean isPendingConfirmWindowExpired(Asset asset, LocalDateTime now) {
        LocalDateTime expiresAt = asset.getUploadExpiresAt();
        return expiresAt != null && expiresAt.plusMinutes(PENDING_CONFIRM_GRACE_MINUTES).isBefore(now);
    }

    private static final java.util.regex.Pattern CANONICAL_STAGING_KEY_PATTERN =
            java.util.regex.Pattern.compile("^(users/[0-9]+/notes/[0-9]+)/assets/(.+)\\z",
                    java.util.regex.Pattern.DOTALL);

    private String generateS3Key(Long userId, Long noteId, String fileName) {
        String uuid = UUID.randomUUID().toString();
        return String.format("users/%d/notes/%d/assets/%s_%s",
                userId, noteId, uuid, sanitizeKeyLeaf(fileName));
    }

    private static String sanitizeKeyLeaf(String rawLeaf) {
        if (rawLeaf == null || rawLeaf.isBlank()) {
            return "file";
        }
        StringBuilder sb = new StringBuilder(rawLeaf.length());
        for (int i = 0; i < rawLeaf.length(); i++) {
            char c = rawLeaf.charAt(i);
            if (c == '/' || c == '\\' || c == '\r' || c == '\n'
                    || Character.isISOControl(c)
                    || Character.getType(c) == Character.LINE_SEPARATOR
                    || Character.getType(c) == Character.PARAGRAPH_SEPARATOR) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean isLegacyTokenlessPromotionIntent(Asset asset) {
        return asset != null
                && asset.getPendingConfirmedObjectKey() != null
                && asset.getPromotionToken() == null
                && asset.getPromotionClaimedUntil() == null;
    }

    @Override
    public DownloadUrlResponse generateDownloadUrl(Long userId, Long assetId) {
        // 1. Asset 존재 확인
        Asset asset = assetRepository.findById(assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ASSET4041));

        // 2. 권한 검증 (본인 소유 자산인지 확인)
        if (!asset.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.ASSET4031);
        }

        // 3. 업로드 완료 상태 검증
        if (asset.getStatus() != AssetStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.ASSET4006);
        }

        // 3. Presigned URL 생성
        LocalDateTime expiresAt = LocalDateTime.now().plusMinutes(PRESIGNED_URL_DURATION_MINUTES);
        String downloadUrl = s3Service.generatePresignedDownloadUrl(
                asset.getObjectKey(),
                asset.getFileName(),
                PRESIGNED_URL_DURATION_MINUTES
        );

        log.debug("[Asset] 다운로드 URL 발급 완료 - assetId: {}", assetId);

        return DownloadUrlResponse.of(asset.getId(), asset.getFileName(), downloadUrl, expiresAt);
    }

    @Override
    @Transactional
    public AssetDetailResponse confirmUpload(Long userId, Long assetId) {
        // 1. Asset 존재 확인
        Asset asset = assetRepository.findById(assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ASSET4041));

        // 2. 권한 검증
        if (!asset.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.ASSET4031);
        }

        // 3. 이미 확인된 자산인지 확인 (중복 호출 방지)
        if (asset.getStatus() == AssetStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.ASSET4091);
        }
        if (asset.getStatus() != AssetStatus.PENDING) {
            throw new BusinessException(ErrorCode.ASSET4006);
        }
        if (isPendingConfirmWindowExpired(asset, LocalDateTime.now())) {
            Long expiredAssetId = asset.getId();
            Long expiredNoteId = asset.getNoteId();
            executeRequiresNew(() -> expireSinglePendingAsset(expiredNoteId, expiredAssetId));
            throw new BusinessException(ErrorCode.ASSET4006);
        }

        // Note 행 잠금(FOR NO KEY UPDATE)으로 동일 Note의 동시 발급·확정·삭제·썸네일 쓰기를 직렬화한다.
        noteRepository.lockByIdForNoKeyUpdate(asset.getNoteId());
        if (entityManager != null) {
            entityManager.clear();
        }
        asset = assetRepository.findById(assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ASSET4041));
        if (asset.getStatus() == AssetStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.ASSET4091);
        }
        if (asset.getStatus() != AssetStatus.PENDING) {
            throw new BusinessException(ErrorCode.ASSET4006);
        }
        final LocalDateTime confirmReferenceTime = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        if (isPendingConfirmWindowExpired(asset, confirmReferenceTime)) {
            throw new BusinessException(ErrorCode.ASSET4006);
        }
        if (isLegacyTokenlessPromotionIntent(asset)) {
            // 구버전(edb9ae0)이 토큰/lease 없이 진행 중인 승격 행은 staging 검증/실패 정리 단계로
            // 진입해 intent나 staging 세대를 지우지 않도록 즉시 fail-closed로 거절한다.
            throw new BusinessException(ErrorCode.ASSET4091);
        }

        // 4. S3/GCS 메타데이터·바이트 스트림 상한(형식별 단일 한도)·시그니처·SHA-256 검증
        //    검증/정책 거부 시에만 PENDING→FAILED 전환 후 객체를 정리하고, 일시적 GCS 오류는 재시도 가능 상태로 보존한다.
        final String stagingS3Key = asset.getObjectKey();
        final String mimeType = asset.getMimeType();
        long effectiveMaxBytes = maxBytesForMimeType(mimeType);

        GcsService.PinnedBlobBytes pinned = null;
        byte[] verifiedBytes;
        AssetContentValidator.ValidatedAssetMetadata validated;
        try {
            pinned = s3Service.readFileBytesBoundedPinned(stagingS3Key, effectiveMaxBytes, ErrorCode.ASSET4002);
            verifiedBytes = pinned != null ? pinned.bytes() : null;
            validated = assetContentValidator.validate(verifiedBytes, mimeType);
            validateFileSize(validated.byteSize(), mimeType);
            if (asset.getPurpose() == AssetPurpose.NOTE_ASSET && validated.byteSize() > asset.getFileSize()) {
                validateStorageCapacity(
                        asset.getNoteId(),
                        validated.byteSize() - asset.getFileSize(),
                        confirmReferenceTime,
                        asset.getId());
            }
        } catch (BusinessException e) {
            if (isValidationOrPolicyRejection(e.getErrorCode())) {
                cleanupRejectedUpload(asset.getId(), stagingS3Key, pinned != null ? pinned.generation() : null);
            }
            throw e;
        }

        // 4.5. REQUIRES_NEW 단일 트랜잭션 안에서 이전 시도 만료 확인·이전 키 outbox 인계·새 토큰/lease 선점·
        //      현재 시도 지연 쓰기 수거용 안전망 outbox 등록을 원자 처리한다.
        final String promotionToken = UUID.randomUUID().toString();
        final String attemptSuffix = promotionToken.substring(0, 8);
        final String confirmedS3Key = buildConfirmedS3Key(stagingS3Key, validated.sha256(), attemptSuffix);
        final String expectedPendingThumbnailKey = mimeType.startsWith("image/")
                ? ThumbnailService.generateTrackedThumbnailS3Key(confirmedS3Key, null)
                : null;
        final Long stagingGeneration = pinned != null ? pinned.generation() : null;
        final Long assetIdRef = asset.getId();
        final boolean txSyncActive = TransactionSynchronizationManager.isSynchronizationActive();
        final LocalDateTime claimUntil = LocalDateTime.now().plusMinutes(PROMOTION_CLAIM_MINUTES);

        final PromotionSafetyHandle safetyHandle = executeRequiresNew(() -> claimPendingPromotionIntent(
                assetIdRef, confirmedS3Key, stagingS3Key, stagingGeneration,
                promotionToken, claimUntil, expectedPendingThumbnailKey));
        if (entityManager != null && entityManager.contains(asset)) {
            entityManager.refresh(asset);
        } else {
            asset = assetRepository.findById(assetIdRef).orElse(asset);
        }

        final java.util.concurrent.atomic.AtomicBoolean confirmedUploadUncertain =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean thumbUploadUncertain =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        if (txSyncActive) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                        reconcileRolledBackPromotion(
                                assetIdRef,
                                confirmedS3Key,
                                expectedPendingThumbnailKey,
                                promotionToken,
                                safetyHandle,
                                confirmedUploadUncertain.get(),
                                thumbUploadUncertain.get());
                    }
                    // STATUS_UNKNOWN(커밋 결과 불명확) 시 즉시 삭제하지 않고 reconciler 및 안전망 outbox가 DB ACTIVE 확인 후 정리한다.
                }
            });
        }

        if (!confirmedS3Key.equals(stagingS3Key)) {
            // 외부 GCS 쓰기 직전 펜스: lease/키가 만료·회수되었거나 안전망 outbox가 이미 선점됐으면 업로드를 중단한다.
            if (!assetRepository.existsActivePromotionClaim(assetIdRef, promotionToken, confirmedS3Key, LocalDateTime.now())
                    || (safetyHandle != null
                            && safetyHandle.confirmedSafetyOutboxId() != null
                            && safetyHandle.confirmedSafetyOutboxId() > 0
                            && !storageCleanupOutboxService.isNeverClaimed(safetyHandle.confirmedSafetyOutboxId()))) {
                log.warn("[Asset] 승격 GCS 업로드 직전 토큰/안전망 펜스 불일치로 중단 - assetId: {}", assetId);
                throw new BusinessException(ErrorCode.ASSET4091);
            }
            try (ByteArrayInputStream verifiedStream = new ByteArrayInputStream(verifiedBytes)) {
                s3Service.uploadFile(confirmedS3Key, verifiedStream, verifiedBytes.length, mimeType);
            } catch (BusinessException e) {
                confirmedUploadUncertain.set(true);
                throw e;
            } catch (Exception e) {
                confirmedUploadUncertain.set(true);
                throw new BusinessException(ErrorCode.COMMON500);
            }
        }

        // 5. PENDING + promotionToken + 유효 lease 조건부 DB UPDATE로만 ACTIVE 전이 (만료된 지연 쓰기 차단)
        int activated = assetRepository.activateIfPendingAndTokenMatches(
                assetIdRef,
                promotionToken,
                LocalDateTime.now(),
                confirmedS3Key,
                validated.sha256(),
                validated.byteSize(),
                validated.pageCount(),
                validated.pixelWidth(),
                validated.pixelHeight(),
                validated.pixelCount()
        );
        if (activated == 0) {
            log.warn("[Asset] 승격 토큰/lease 소유권 상실로 확정 중단 - assetId: {}", assetId);
            throw new BusinessException(ErrorCode.ASSET4091);
        }
        // 같은 트랜잭션 안에서 현재 시도의 confirmed 지연 쓰기 안전망 outbox가 한 번도 선점되지 않았음을 검증하고 제거한다.
        // 이미지 썸네일 안전망(thumbSafetyOutboxId)은 실제 썸네일이 성공 연결될 때만 제거하고, fallback 시에는 보존한다.
        if (safetyHandle != null
                && !storageCleanupOutboxService.deleteOutboxIfNeverClaimedInCurrentTx(safetyHandle.confirmedSafetyOutboxId())) {
            log.warn("[Asset] 승격 안전망 outbox가 이미 정리 선점 이력이 있어 확정을 중단 - assetId: {}", assetId);
            throw new BusinessException(ErrorCode.ASSET4091);
        }
        if (entityManager != null) {
            entityManager.clear();
        }
        asset = assetRepository.findById(assetIdRef).orElse(asset);

        // 6. 썸네일 생성 및 스테이징 객체 정리
        final Long savedAssetId = asset.getId();

        // 이미지 파일인 경우: 이미 검증·고정된 verifiedBytes로 동기 썸네일 생성 (mutable key 재조회 차단)
        if (mimeType.startsWith("image/")) {
            String thumbnailS3Key = null;
            boolean thumbSafetyIntact = safetyHandle == null
                    || safetyHandle.thumbSafetyOutboxId() == null
                    || safetyHandle.thumbSafetyOutboxId() <= 0
                    || storageCleanupOutboxService.isNeverClaimed(safetyHandle.thumbSafetyOutboxId());
            if (thumbSafetyIntact) {
                try {
                    thumbUploadUncertain.set(true);
                    thumbnailS3Key = thumbnailService.generateThumbnailSync(verifiedBytes, confirmedS3Key, mimeType);
                    if (thumbnailS3Key != null && thumbnailS3Key.equals(expectedPendingThumbnailKey)) {
                        thumbUploadUncertain.set(false);
                    }
                } catch (Exception e) {
                    log.error("[Asset] 이미지 썸네일 생성 중 오류 - assetId: {}, error: {}", savedAssetId, e.getMessage(), e);
                }
            } else {
                log.warn("[Asset] 이미지 썸네일 안전망 outbox가 이미 정리 선점되어 확정 원본 fallback 사용 - assetId: {}",
                        savedAssetId);
            }

            boolean linkedDedicatedThumbnail = false;
            if (thumbnailS3Key != null && thumbnailS3Key.equals(expectedPendingThumbnailKey)) {
                boolean removedThumbSafety = safetyHandle == null
                        || storageCleanupOutboxService.deleteOutboxIfNeverClaimedInCurrentTx(safetyHandle.thumbSafetyOutboxId());
                if (removedThumbSafety) {
                    linkedDedicatedThumbnail = true;
                } else {
                    log.warn("[Asset] 이미지 썸네일 생성 중 안전망 outbox가 선점되어 확정 원본 fallback 사용 - assetId: {}, thumbKey: {}",
                            savedAssetId, expectedPendingThumbnailKey);
                    storageCleanupOutboxService.enqueueInCurrentTx(
                            expectedPendingThumbnailKey, null, LocalDateTime.now().plusMinutes(PROMOTION_LATE_WRITE_GRACE_MINUTES));
                }
            }

            if (!linkedDedicatedThumbnail) {
                // 디코딩/업로드 실패 또는 안전망 선점 시 불변 확정 원본을 fallback으로 사용하고
                // 미참조 썸네일 키의 안전망 outbox(thumbSafetyOutboxId)는 삭제하지 않고 유지한다.
                thumbnailS3Key = confirmedS3Key;
                log.warn("[Asset] 이미지 썸네일 생성 실패/fallback - 확정 원본 사용 및 썸네일 안전망 보존 - assetId: {}, mimeType: {}",
                        savedAssetId, mimeType);
            }

            asset.updateThumbnail(thumbnailS3Key);
            assetRepository.save(asset);
            log.info("[Asset] 이미지 썸네일 연결 완료 (동기) - assetId: {}, thumbnailS3Key: {}",
                    savedAssetId, thumbnailS3Key);
        }

        // NOTE_ASSET PDF 확정 업로드에는 동일 트랜잭션 안에서 영속 색인 job을 등록한다.
        // TURN_ATTACHMENT와 이미지에는 색인 job을 만들지 않는다.
        AssetIndexStatusView indexStatusView = null;
        AssetIndexCoordinationService indexCoordination = getAssetIndexCoordinationService();
        if (indexCoordination != null) {
            indexStatusView = indexCoordination.enqueueOnConfirmInCurrentTx(asset);
        }

        // TURN_ATTACHMENT 확정 업로드에는 불투명 UUID attachmentId를 발급한다.
        String attachmentId = null;
        if (asset.getPurpose() == AssetPurpose.TURN_ATTACHMENT) {
            TurnAttachmentStagingService staging = applicationContext != null
                    ? applicationContext.getBeanProvider(TurnAttachmentStagingService.class).getIfAvailable()
                    : null;
            if (staging != null) {
                UUID issued = staging.createOrGetForConfirmedTurnAttachment(asset);
                attachmentId = issued != null ? issued.toString() : null;
            }
        }

        final boolean hasSeparateStaging = !confirmedS3Key.equals(stagingS3Key);
        final boolean asyncPdfThumb = mimeType.equals("application/pdf");
        if (asyncPdfThumb) {
            // confirmUpload와 동일 트랜잭션에 비동기 PDF 썸네일 영속 작업을 기록해
            // 커밋 직후 SIGTERM/scale-to-zero 시에도 유지보수 Job이 생성을 재개할 수 있게 한다.
            thumbnailService.enqueuePdfThumbnailJobInCurrentTx(savedAssetId);
        }
        if (txSyncActive) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    if (hasSeparateStaging) {
                        attemptActiveStagingCleanup(savedAssetId, stagingS3Key, stagingGeneration);
                    }
                    if (asyncPdfThumb) {
                        thumbnailService.generateThumbnailAsync(savedAssetId, confirmedS3Key, mimeType);
                    }
                }
            });
        } else if (hasSeparateStaging) {
            attemptActiveStagingCleanup(savedAssetId, stagingS3Key, stagingGeneration);
        }

        log.info("[Asset] 업로드 확인 완료 - assetId: {}, userId: {}, ocrStatus: {}, indexStatus: {}",
                assetId, userId, asset.getOcrStatus(),
                indexStatusView != null ? indexStatusView.statusWireValue() : "none");

        // 썸네일 URL 생성 (있는 경우)
        String thumbnailUrl = asset.getThumbnailObjectKey() != null
                ? s3Service.getThumbnailUrl(asset.getThumbnailObjectKey())
                : null;

        return AssetDetailResponse.from(asset, thumbnailUrl, attachmentId, indexStatusView);
    }

    @Override
    public AssetDetailResponse getAssetDetail(Long userId, Long assetId) {
        // 1. Asset 존재 확인
        Asset asset = assetRepository.findById(assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ASSET4041));

        // 2. 권한 검증
        if (!asset.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.ASSET4031);
        }

        log.debug("[Asset] 자산 상세 조회 - assetId: {}, ocrStatus: {}", assetId, asset.getOcrStatus());

        // 썸네일 URL 생성 (있는 경우)
        String thumbnailUrl = asset.getThumbnailObjectKey() != null
                ? s3Service.getThumbnailUrl(asset.getThumbnailObjectKey())
                : null;

        String attachmentId = null;
        if (asset.getPurpose() == AssetPurpose.TURN_ATTACHMENT && asset.getStatus() == AssetStatus.ACTIVE) {
            TurnAttachmentStagingService staging = applicationContext != null
                    ? applicationContext.getBeanProvider(TurnAttachmentStagingService.class).getIfAvailable()
                    : null;
            if (staging != null) {
                attachmentId = staging.findUsableAttachmentId(asset.getId()).map(UUID::toString).orElse(null);
            }
        }

        AssetIndexCoordinationService indexCoordination = getAssetIndexCoordinationService();
        AssetIndexStatusView indexStatusView = indexCoordination != null
                ? indexCoordination.getStatusForAsset(asset)
                : null;

        return AssetDetailResponse.from(asset, thumbnailUrl, attachmentId, indexStatusView);
    }

    @Override
    @Transactional
    public void deleteAsset(Long userId, Long assetId) {
        // 1. Asset 존재 확인
        Asset asset = assetRepository.findById(assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ASSET4041));

        // 2. 권한 검증
        if (!asset.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.ASSET4031);
        }

        // run이 의존한 asset은 hard delete할 수 없다 (S13 DELETING 전환 전, 접수와 같은 Note 잠금 순서)
        runAssetDeletionGuard.requireNoRunDependency(List.of(asset.getNoteId()), List.of(assetId));

        // Note 잠금 획득 후 L1 캐시를 비우고 최신 자산 상태·키를 재조회한다.
        if (entityManager != null) {
            entityManager.clear();
        }
        Asset freshAsset = assetRepository.findById(assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ASSET4041));

        List<StorageCleanupOutboxService.CleanupTarget> cleanupTargets =
                storageCleanupOutboxService.collectTargets(List.of(freshAsset));

        // 2.5. Note Asset PDF 삭제 시 진행 중인 색인 job 즉시 취소 + Brain revoke 영속 outbox 적재
        AssetIndexCoordinationService indexCoordination = getAssetIndexCoordinationService();
        if (indexCoordination != null) {
            indexCoordination.cancelAndScheduleRevokeInCurrentTx(List.of(freshAsset), "asset_deleted");
        }

        // 3. DB Asset 레코드 삭제 (먼저 수행)
        assetRepository.delete(freshAsset);

        // 4. 영속 cleanup outbox 등록 및 커밋 후 즉시 삭제 시도 (staging/pendingConfirmed 포함, 미만료 write window 보호)
        storageCleanupOutboxService.enqueueAndScheduleAfterCommit(cleanupTargets);

        log.info("[Asset] 자산 삭제 완료 (DB) - assetId: {}, userId: {}", assetId, userId);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markOcrFailed(Long assetId) {
        assetRepository.findById(assetId).ifPresent(asset -> {
            if (asset.getOcrStatus() == Asset.OcrStatus.processing) {
                asset.failOcr();
                assetRepository.save(asset);
                log.warn("[OCR] OCR 상태를 failed로 변경 - assetId: {}", assetId);
            }
        });
    }

    @Override
    public void markTimedOutOcrAsFailed() {
        markTimedOutOcrAsFailed(DEFAULT_MAINTENANCE_BATCH_SIZE, DEFAULT_OCR_TIMEOUT_BUDGET_MS, System::nanoTime);
    }

    @Override
    public BoundedMaintenanceResult markTimedOutOcrAsFailed(
            int batchSize, long timeBudgetMs, java.util.function.LongSupplier nanoTimeSupplier) {
        int boundedBatch = Math.max(1, batchSize);
        long boundedBudgetMs = Math.max(1L, timeBudgetMs);
        java.util.function.LongSupplier clock = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
        long deadlineNanos = clock.getAsLong() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(boundedBudgetMs);
        LocalDateTime timeoutThreshold = LocalDateTime.now().minusMinutes(OCR_TIMEOUT_MINUTES);

        int totalProcessed = 0;
        try {
            while (!DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                List<Asset> fetched = executeRequiresNewUntil(
                        () -> assetRepository.findByOcrStatusAndUpdatedAtBeforeOrderByUpdatedAtAscIdAsc(
                                Asset.OcrStatus.processing,
                                timeoutThreshold,
                                org.springframework.data.domain.PageRequest.of(0, boundedBatch + 1)),
                        deadlineNanos, clock);
                DbDeadlineSupport.requireRemainingMs(deadlineNanos, clock, DEFAULT_OCR_TIMEOUT_BUDGET_MS);
                if (fetched == null || fetched.isEmpty()) {
                    return new BoundedMaintenanceResult(totalProcessed, false);
                }
                boolean hasMoreBeyondBatch = fetched.size() > boundedBatch;
                List<Asset> batch = hasMoreBeyondBatch ? fetched.subList(0, boundedBatch) : fetched;
                log.info("[OCR] 타임아웃된 OCR 처리 자산 배치 발견 - batchSize: {}, hasMore: {}",
                        batch.size(), hasMoreBeyondBatch);

                int batchUpdated = 0;
                for (Asset asset : batch) {
                    Long assetId = asset.getId();
                    boolean failedNow = Boolean.TRUE.equals(executeRequiresNewUntil(() -> assetRepository.findById(assetId)
                            .filter(current -> current.getOcrStatus() == Asset.OcrStatus.processing
                                    && current.getUpdatedAt() != null
                                    && current.getUpdatedAt().isBefore(timeoutThreshold))
                            .map(current -> {
                                DbDeadlineSupport.applyToEntityManager(
                                        entityManager, deadlineNanos, clock, DEFAULT_OCR_TIMEOUT_BUDGET_MS);
                                current.failOcr();
                                assetRepository.saveAndFlush(current);
                                DbDeadlineSupport.requireRemainingMs(
                                        deadlineNanos, clock, DEFAULT_OCR_TIMEOUT_BUDGET_MS);
                                log.warn("[OCR] OCR 타임아웃으로 failed 처리 - assetId: {}, updatedAt: {}",
                                        current.getId(), current.getUpdatedAt());
                                return true;
                            })
                            .orElse(false), deadlineNanos, clock));
                    if (failedNow) {
                        batchUpdated++;
                        totalProcessed++;
                    }
                }
                if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                    break;
                }
                if (!hasMoreBeyondBatch) {
                    return new BoundedMaintenanceResult(totalProcessed, false);
                }
                if (batchUpdated == 0) {
                    break;
                }
            }
        } catch (DbDeadlineSupport.DeadlineExceededException expired) {
            // The current transaction rolled back. Only prior committed updates count.
        } catch (RuntimeException failure) {
            // PostgreSQL timeouts use whole milliseconds and can fire just before the deadline.
            if (!DbDeadlineSupport.isPostgresTimeout(failure)
                    || DbDeadlineSupport.remainingMs(deadlineNanos, clock, DEFAULT_OCR_TIMEOUT_BUDGET_MS) > 1L) {
                throw failure;
            }
        }
        return new BoundedMaintenanceResult(totalProcessed, true);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateAssetThumbnail(Long assetId, String thumbnailS3Key) {
        Asset asset = assetRepository.findById(assetId)
                .orElseThrow(() -> {
                    log.warn("[Asset] Asset 미존재로 썸네일 연결 실패 - assetId: {}, thumbnailS3Key: {}",
                            assetId, thumbnailS3Key);
                    return new BusinessException(ErrorCode.ASSET4041);
                });

        asset.updateThumbnail(thumbnailS3Key);
        assetRepository.save(asset);
        log.info("[Asset] Asset 썸네일 업데이트 완료 - assetId: {}, thumbnailS3Key: {}",
                assetId, thumbnailS3Key);
    }

    private static boolean isValidationOrPolicyRejection(ErrorCode errorCode) {
        return errorCode == ErrorCode.ASSET4001
                || errorCode == ErrorCode.ASSET4002
                || errorCode == ErrorCode.STORAGE4002
                || errorCode == ErrorCode.STORAGE4005;
    }

    static String buildConfirmedS3Key(String stagingS3Key, String sha256) {
        return buildConfirmedS3Key(stagingS3Key, sha256, null);
    }

    static String buildConfirmedS3Key(String stagingS3Key, String sha256, String attemptSuffix) {
        String shaPrefix = (sha256 != null && sha256.length() >= 16) ? sha256.substring(0, 16) : "verified";
        String prefix = (attemptSuffix != null && !attemptSuffix.isBlank())
                ? shaPrefix + "-" + attemptSuffix
                : shaPrefix;

        String confirmedDir;
        String safeLeaf;
        java.util.regex.Matcher canonical = CANONICAL_STAGING_KEY_PATTERN.matcher(stagingS3Key);
        if (canonical.matches()) {
            // 파일명에 '/'가 포함되어 이미 발급된 staging 키(users/{u}/notes/{n}/assets/{uuid}_dir/file.png)도
            // 노트 바로 아래 canonical /confirmed/{single-leaf} 경로로 정규화한다.
            confirmedDir = canonical.group(1) + "/confirmed";
            safeLeaf = sanitizeKeyLeaf(canonical.group(2));
        } else {
            int lastSlash = stagingS3Key.lastIndexOf('/');
            String dir = lastSlash >= 0 ? stagingS3Key.substring(0, lastSlash) : "";
            String leaf = lastSlash >= 0 ? stagingS3Key.substring(lastSlash + 1) : stagingS3Key;
            confirmedDir = dir.endsWith("/assets")
                    ? dir.substring(0, dir.length() - "/assets".length()) + "/confirmed"
                    : (dir.isEmpty() ? "confirmed" : dir + "/confirmed");
            safeLeaf = sanitizeKeyLeaf(leaf);
        }

        int sep = safeLeaf.indexOf('_');
        String confirmedLeaf = sep > 0
                ? safeLeaf.substring(0, sep) + "-" + prefix + safeLeaf.substring(sep)
                : prefix + "_" + safeLeaf;
        String candidate = confirmedDir + "/" + confirmedLeaf;
        if (candidate.length() > 500) {
            int maxLeaf = Math.max(16, 500 - confirmedDir.length() - 1);
            confirmedLeaf = confirmedLeaf.substring(0, maxLeaf);
            candidate = confirmedDir + "/" + confirmedLeaf;
        }
        return candidate;
    }

    private PromotionSafetyHandle claimPendingPromotionIntent(
            Long assetId, String confirmedKey, String stagingKey, Long stagingGeneration,
            String promotionToken, LocalDateTime claimedUntil, String pendingThumbnailKey) {
        LocalDateTime now = LocalDateTime.now();
        Asset current = assetRepository.findById(assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ASSET4091));
        if (current.getStatus() != AssetStatus.PENDING) {
            throw new BusinessException(ErrorCode.ASSET4091);
        }
        if (isLegacyTokenlessPromotionIntent(current)) {
            // 구버전(edb9ae0)이 토큰/lease 없이 진행 중인 승격 intent는 회수하지 않고 fail-closed로 거절한다.
            throw new BusinessException(ErrorCode.ASSET4091);
        }
        if (current.getPromotionClaimedUntil() != null && !current.getPromotionClaimedUntil().isBefore(now)) {
            throw new BusinessException(ErrorCode.ASSET4091);
        }
        String prevConfirmed = current.getPendingConfirmedObjectKey();
        String prevThumb = current.getPendingThumbnailObjectKey();
        int updated = assetRepository.claimPromotionIntentIfAvailable(
                assetId, confirmedKey, pendingThumbnailKey, stagingKey, stagingGeneration,
                promotionToken, now, claimedUntil);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.ASSET4091);
        }
        // 선점 성공이 확정된 동일 트랜잭션 안에서 만료된 이전 시도 키를 outbox에 인계하고,
        // 현재 시도 역시 만료 정리 이후 늦은 GCS 쓰기·프로세스 중단 시에도 수거되도록 후속 안전망 outbox를 영속화한다.
        if (prevConfirmed != null) {
            storageCleanupOutboxService.enqueueInCurrentTx(prevConfirmed, null, now);
        }
        if (prevThumb != null) {
            storageCleanupOutboxService.enqueueInCurrentTx(prevThumb, null, now);
        }
        LocalDateTime lateWriteSweepAt = claimedUntil.plusMinutes(PROMOTION_LATE_WRITE_GRACE_MINUTES);
        Long confirmedSafetyId = storageCleanupOutboxService.enqueueInCurrentTx(confirmedKey, null, lateWriteSweepAt);
        Long thumbSafetyId = (pendingThumbnailKey != null && !pendingThumbnailKey.equals(confirmedKey))
                ? storageCleanupOutboxService.enqueueInCurrentTx(pendingThumbnailKey, null, lateWriteSweepAt)
                : null;
        return new PromotionSafetyHandle(confirmedSafetyId, thumbSafetyId);
    }

    private void reconcileRolledBackPromotion(
            Long assetId, String confirmedKey, String pendingThumbKey, String promotionToken,
            PromotionSafetyHandle safetyHandle, boolean confirmedUploadUncertain, boolean thumbUploadUncertain) {
        Long confirmedSafetyId = safetyHandle != null ? safetyHandle.confirmedSafetyOutboxId() : null;
        Long thumbSafetyId = safetyHandle != null ? safetyHandle.thumbSafetyOutboxId() : null;

        try {
            s3Service.deleteFile(confirmedKey);
            if (!confirmedUploadUncertain) {
                storageCleanupOutboxService.deleteOutboxIfNeverClaimedRequiresNew(confirmedSafetyId);
            } else {
                // 원격 쓰기 결과가 불명확한 상태에서 즉시 삭제가 404 정상 반환할 수 있으므로
                // 지연 안전망 outbox 행을 제거하지 않고 그대로 보존한다.
                log.info("[Asset] 불명확한 confirmed 업로드 롤백 - 지연 안전망 outbox 보존 - assetId: {}, outboxId: {}",
                        assetId, confirmedSafetyId);
            }
        } catch (Exception e) {
            log.warn("[Asset] 롤백된 confirmed GCS 객체 정리 실패 (지연 안전망 보존 + 즉시 재시도 outbox 추가) - assetId: {}, key: {}, error: {}",
                    assetId, confirmedKey, e.getMessage());
            // 기존 지연 안전망(confirmedSafetyId)을 앞당겨 소진하지 않고 유지하면서 즉시 재시도 행을 별도 추가한다.
            storageCleanupOutboxService.enqueueRequiresNew(confirmedKey, null, LocalDateTime.now());
        }
        if (pendingThumbKey != null && !pendingThumbKey.equals(confirmedKey)) {
            try {
                s3Service.deleteFile(pendingThumbKey);
                if (!thumbUploadUncertain) {
                    storageCleanupOutboxService.deleteOutboxIfNeverClaimedRequiresNew(thumbSafetyId);
                } else {
                    log.info("[Asset] 불명확한 이미지 썸네일 업로드 롤백 - 지연 안전망 outbox 보존 - assetId: {}, outboxId: {}",
                            assetId, thumbSafetyId);
                }
            } catch (Exception e) {
                log.warn("[Asset] 롤백된 고아 썸네일 GCS 객체 정리 실패 (지연 안전망 보존 + 즉시 재시도 outbox 추가) - assetId: {}, key: {}, error: {}",
                        assetId, pendingThumbKey, e.getMessage());
                storageCleanupOutboxService.enqueueRequiresNew(pendingThumbKey, null, LocalDateTime.now());
            }
        }
        // 시도별 고유 키를 사용하므로 outbox 이월 여부와 무관하게 이전 토큰·lease를 즉시 해제해 재시도를 허용한다.
        executeRequiresNew(() -> assetRepository.clearPendingPromotionIfTokenMatches(assetId, promotionToken) > 0);
    }

    private void attemptActiveStagingCleanup(Long assetId, String stagingKey, Long generation) {
        boolean generationCleared = generation == null;
        if (generation != null) {
            try {
                s3Service.deleteFile(stagingKey, generation);
                generationCleared = true;
                executeRequiresNew(() -> clearStagingGeneration(assetId, generation));
            } catch (Exception e) {
                log.warn("[Asset] 확정 후 staging generation 정리 실패 - assetId: {}, key: {}, gen: {}, error: {}",
                        assetId, stagingKey, generation, e.getMessage());
            }
        }
        if (!generationCleared) {
            return;
        }
        Boolean expiredActive = executeRequiresNew(() -> isActiveAssetWriteWindowExpired(assetId));
        if (!Boolean.TRUE.equals(expiredActive)) {
            return;
        }
        try {
            if (generation != null) {
                s3Service.deleteFile(stagingKey);
            } else {
                deleteObjectWithOptionalGeneration(stagingKey, null);
            }
            executeRequiresNew(() -> clearStagingTracking(assetId, stagingKey));
        } catch (Exception e) {
            log.warn("[Asset] 만료 staging 키 정리 실패 - assetId: {}, key: {}, error: {}",
                    assetId, stagingKey, e.getMessage());
        }
    }

    private void cleanupRejectedUpload(Long assetId, String s3Key, Long generation) {
        boolean markedFailed = false;
        try {
            markedFailed = Boolean.TRUE.equals(executeRequiresNew(
                    () -> markPendingAssetFailed(assetId, s3Key, generation)));
        } catch (Exception e) {
            log.warn("[Asset] 거부된 업로드 FAILED 전이 실패 - assetId: {}, error: {}", assetId, e.getMessage());
        }
        if (!markedFailed) {
            return;
        }
        boolean deletedGeneration = false;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                deleteObjectWithOptionalGeneration(s3Key, generation);
                deletedGeneration = true;
                break;
            } catch (Exception e) {
                log.warn("[Asset] 거부된 업로드 GCS 정리 실패 (시도 {}/2) - assetId: {}, s3Key: {}, generation: {}, error: {}",
                        attempt, assetId, s3Key, generation, e.getMessage());
            }
        }
        if (!deletedGeneration) {
            return;
        }
        if (generation != null) {
            try {
                executeRequiresNew(() -> clearStagingGeneration(assetId, generation));
            } catch (Exception e) {
                log.warn("[Asset] FAILED staging generation 초기화 실패 - assetId: {}, error: {}",
                        assetId, e.getMessage());
            }
        }
        Boolean expiredFailed = executeRequiresNew(() -> isFailedAssetWriteWindowExpired(assetId));
        if (!Boolean.TRUE.equals(expiredFailed)) {
            return;
        }
        try {
            if (generation != null) {
                s3Service.deleteFile(s3Key);
            }
            executeRequiresNew(() -> deleteFailedAssetById(assetId));
        } catch (Exception e) {
            log.warn("[Asset] 만료 FAILED 자산 최종 정리 실패 - assetId: {}, error: {}", assetId, e.getMessage());
        }
    }

    @Override
    public void cleanupFailedUploadAssets() {
        cleanupFailedUploadAssetsBounded(
                StorageCleanupOutboxService.RECONCILE_MAX_PAGES_PER_RUN,
                DEFAULT_MAINTENANCE_BATCH_SIZE,
                StorageCleanupOutboxService.RECONCILE_TIME_BUDGET_MS,
                System::nanoTime);
    }

    @Override
    public void cleanupFailedUploadAssets(int reconcileMaxPages, long reconcileTimeBudgetMs) {
        cleanupFailedUploadAssetsBounded(
                reconcileMaxPages,
                DEFAULT_MAINTENANCE_BATCH_SIZE,
                reconcileTimeBudgetMs,
                System::nanoTime);
    }

    @Override
    public BoundedMaintenanceResult cleanupFailedUploadAssetsBounded(
            int reconcileMaxPages, int batchSize, long stageTimeBudgetMs,
            java.util.function.LongSupplier nanoTimeSupplier) {
        int boundedBatch = Math.max(1, batchSize);
        long boundedBudgetMs = Math.max(1L, stageTimeBudgetMs);
        java.util.function.LongSupplier clock = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
        long deadlineNanos = clock.getAsLong() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(boundedBudgetMs);

        int totalProcessed = 0;
        boolean deferred = false;

        try {
            BoundedMaintenanceResult promoRes = reconcilePendingPromotions(boundedBatch, deadlineNanos, clock);
            totalProcessed += promoRes.processed();
            deferred |= promoRes.deferred();

            BoundedMaintenanceResult pendingRes = reconcileExpiredPendingAssets(boundedBatch, deadlineNanos, clock);
            totalProcessed += pendingRes.processed();
            deferred |= pendingRes.deferred();

            BoundedMaintenanceResult failedRes = reconcileFailedAssets(boundedBatch, deadlineNanos, clock);
            totalProcessed += failedRes.processed();
            deferred |= failedRes.deferred();

            BoundedMaintenanceResult stagingRes = reconcileActiveStagingCleanups(boundedBatch, deadlineNanos, clock);
            totalProcessed += stagingRes.processed();
            deferred |= stagingRes.deferred();

            TurnAttachmentStagingService staging = applicationContext != null
                    ? applicationContext.getBeanProvider(TurnAttachmentStagingService.class).getIfAvailable()
                    : null;
            if (staging != null) {
                if (clock.getAsLong() < deadlineNanos) {
                    var turnRes = staging.cleanupExpiredUnboundAttachmentsBounded(
                            storageCleanupOutboxService, boundedBatch, deadlineNanos, clock);
                    totalProcessed += turnRes.cleaned();
                    deferred |= turnRes.deferred();
                } else {
                    deferred = true;
                }
            }

            if (clock.getAsLong() < deadlineNanos) {
                var outboxRes = storageCleanupOutboxService.processDueOutboxItemsBounded(
                        boundedBatch, deadlineNanos, clock);
                totalProcessed += outboxRes.processed();
                deferred |= outboxRes.deferred();
            } else {
                deferred = true;
            }

            if (clock.getAsLong() < deadlineNanos) {
                var reconcileRes = storageCleanupOutboxService.reconcileOrphanStorageObjectsUntil(
                        reconcileMaxPages, deadlineNanos, clock);
                totalProcessed += reconcileRes.orphansDeleted();
                deferred |= reconcileRes.deferred();
            } else {
                deferred = true;
            }
        } catch (RuntimeException failure) {
            if (!DbDeadlineSupport.isBudgetExhaustion(failure, deadlineNanos, clock)) {
                throw failure;
            }
            deferred = true;
        }
        return new BoundedMaintenanceResult(totalProcessed, deferred || DbDeadlineSupport.isExpired(deadlineNanos, clock));
    }

    private BoundedMaintenanceResult reconcileExpiredPendingAssets(
            int batchSize, long deadlineNanos, java.util.function.LongSupplier clock) {
        if (clock.getAsLong() >= deadlineNanos) {
            return new BoundedMaintenanceResult(0, true);
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime cutoff = now.minusMinutes(PENDING_CONFIRM_GRACE_MINUTES);
        List<Asset> fetched = executeRequiresNewUntil(
                () -> assetRepository.findExpiredPendingAssets(
                        cutoff, now, org.springframework.data.domain.PageRequest.of(0, batchSize + 1)),
                deadlineNanos, clock);
        if (fetched == null || fetched.isEmpty()) {
            return new BoundedMaintenanceResult(0, false);
        }
        boolean hasMore = fetched.size() > batchSize;
        List<Asset> expired = hasMore ? fetched.subList(0, batchSize) : fetched;
        int processed = 0;
        boolean deferred = hasMore;
        for (Asset candidate : expired) {
            if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                deferred = true;
                break;
            }
            try {
                if (Boolean.TRUE.equals(executeRequiresNewUntil(
                        () -> expireSinglePendingAsset(candidate.getNoteId(), candidate.getId(), deadlineNanos, clock),
                        deadlineNanos, clock))) {
                    processed++;
                }
            } catch (Exception e) {
                log.warn("[Asset] 만료 PENDING 예약 수거 실패 - assetId: {}, error: {}",
                        candidate.getId(), e.getMessage());
                if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                    deferred = true;
                    break;
                }
            }
        }
        return new BoundedMaintenanceResult(processed, deferred);
    }

    private boolean expireSinglePendingAsset(Long noteId, Long assetId) {
        return expireSinglePendingAsset(noteId, assetId, Long.MAX_VALUE, null);
    }

    private boolean expireSinglePendingAsset(Long noteId, Long assetId,
                                             long deadlineNanos, java.util.function.LongSupplier clock) {
        if (DbDeadlineSupport.isBounded(deadlineNanos)) {
            DbDeadlineSupport.applyToEntityManager(
                    entityManager, deadlineNanos, clock, DEFAULT_OCR_TIMEOUT_BUDGET_MS);
        }
        noteRepository.lockByIdForNoKeyUpdate(noteId);
        if (DbDeadlineSupport.isBounded(deadlineNanos)) {
            DbDeadlineSupport.applyToEntityManager(
                    entityManager, deadlineNanos, clock, DEFAULT_OCR_TIMEOUT_BUDGET_MS);
        }
        LocalDateTime now = LocalDateTime.now();
        return assetRepository.findById(assetId)
                .filter(a -> a.getStatus() == AssetStatus.PENDING)
                .filter(a -> isPendingConfirmWindowExpired(a, now))
                .filter(a -> !isLegacyTokenlessPromotionIntent(a))
                .filter(a -> a.getPromotionClaimedUntil() == null || a.getPromotionClaimedUntil().isBefore(now))
                .map(a -> {
                    if (DbDeadlineSupport.isBounded(deadlineNanos)) {
                        DbDeadlineSupport.applyToEntityManager(
                                entityManager, deadlineNanos, clock, DEFAULT_OCR_TIMEOUT_BUDGET_MS);
                    }
                    List<StorageCleanupOutboxService.CleanupTarget> targets =
                            storageCleanupOutboxService.collectTargets(List.of(a));
                    assetRepository.delete(a);
                    assetRepository.flush();
                    if (DbDeadlineSupport.isBounded(deadlineNanos)) {
                        storageCleanupOutboxService.enqueueInCurrentTxUntil(targets, deadlineNanos, clock);
                    } else {
                        storageCleanupOutboxService.enqueueAndScheduleAfterCommit(targets);
                    }
                    return true;
                })
                .orElse(false);
    }

    private BoundedMaintenanceResult reconcilePendingPromotions(
            int batchSize, long deadlineNanos, java.util.function.LongSupplier clock) {
        if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
            return new BoundedMaintenanceResult(0, true);
        }
        List<Asset> fetched = executeRequiresNewUntil(
                () -> assetRepository.findByPendingConfirmedObjectKeyIsNotNullOrderByIdAsc(
                        org.springframework.data.domain.PageRequest.of(0, batchSize + 1)),
                deadlineNanos, clock);
        if (fetched == null || fetched.isEmpty()) {
            return new BoundedMaintenanceResult(0, false);
        }
        boolean hasMore = fetched.size() > batchSize;
        List<Asset> pendingPromotions = hasMore ? fetched.subList(0, batchSize) : fetched;
        int processed = 0;
        boolean deferred = hasMore;
        for (Asset asset : pendingPromotions) {
            if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                deferred = true;
                break;
            }
            String pendingKey = asset.getPendingConfirmedObjectKey();
            if (pendingKey == null) {
                continue;
            }
            if (asset.getStatus() == AssetStatus.ACTIVE && pendingKey.equals(asset.getObjectKey())) {
                try {
                    if (Boolean.TRUE.equals(executeRequiresNewUntil(
                            () -> clearPendingConfirmedKey(asset.getId(), pendingKey, deadlineNanos, clock),
                            deadlineNanos, clock))) {
                        processed++;
                    }
                } catch (Exception e) {
                    log.warn("[Asset] 확정된 pending intent 해제 실패 - assetId: {}, error: {}",
                            asset.getId(), e.getMessage());
                    if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                        deferred = true;
                        break;
                    }
                }
                continue;
            }
            if (isLegacyTokenlessPromotionIntent(asset)) {
                // 구버전(edb9ae0)이 토큰/lease 없이 영속화한 승격 intent는 진행 중일 수 있으므로
                // 신버전 정리가 회수/삭제하지 않고 fail-closed로 보존한다.
                continue;
            }
            LocalDateTime now = LocalDateTime.now();
            if (asset.getPromotionClaimedUntil() == null || asset.getPromotionClaimedUntil().isAfter(now)) {
                continue;
            }
            String reconcileToken = "reconcile-" + UUID.randomUUID();
            LocalDateTime reconcileUntil = now.plusMinutes(PROMOTION_CLAIM_MINUTES);
            Boolean claimed = executeRequiresNewUntil(() -> assetRepository.claimExpiredPromotionForCleanup(
                    asset.getId(), pendingKey, reconcileToken, now, reconcileUntil) > 0, deadlineNanos, clock);
            if (!Boolean.TRUE.equals(claimed)) {
                continue;
            }
            try (var gcsScope = com.proovy.global.infra.gcs.GcsDeadlineContext.scope(deadlineNanos, clock)) {
                s3Service.deleteFile(pendingKey);
                String pendingThumb = asset.getPendingThumbnailObjectKey();
                if (pendingThumb != null && !pendingThumb.equals(pendingKey)
                        && !pendingThumb.equals(asset.getThumbnailObjectKey())) {
                    s3Service.deleteFile(pendingThumb);
                }
                if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                    deferred = true;
                    break;
                }
                executeRequiresNewUntil(() -> assetRepository.clearPendingPromotionIfTokenMatches(
                        asset.getId(), reconcileToken) > 0, deadlineNanos, clock);
                processed++;
            } catch (Exception e) {
                log.warn("[Asset] 고아 confirmed 객체 정리 실패 - assetId: {}, key: {}, error: {}",
                        asset.getId(), pendingKey, e.getMessage());
                if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                    deferred = true;
                    break;
                }
            }
        }
        return new BoundedMaintenanceResult(processed, deferred);
    }

    private BoundedMaintenanceResult reconcileFailedAssets(
            int batchSize, long deadlineNanos, java.util.function.LongSupplier clock) {
        if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
            return new BoundedMaintenanceResult(0, true);
        }
        List<Asset> fetched = executeRequiresNewUntil(
                () -> assetRepository.findByStatusOrderByIdAsc(
                        AssetStatus.FAILED, org.springframework.data.domain.PageRequest.of(0, batchSize + 1)),
                deadlineNanos, clock);
        if (fetched == null || fetched.isEmpty()) {
            return new BoundedMaintenanceResult(0, false);
        }
        boolean hasMore = fetched.size() > batchSize;
        List<Asset> failedAssets = hasMore ? fetched.subList(0, batchSize) : fetched;
        int processed = 0;
        boolean deferred = hasMore;
        for (Asset failed : failedAssets) {
            if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                deferred = true;
                break;
            }
            String key = failed.getStagingObjectKey() != null ? failed.getStagingObjectKey() : failed.getObjectKey();
            Long generation = failed.getStagingGeneration();
            try (var gcsScope = com.proovy.global.infra.gcs.GcsDeadlineContext.scope(deadlineNanos, clock)) {
                if (generation != null) {
                    s3Service.deleteFile(key, generation);
                    if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                        deferred = true;
                        break;
                    }
                    executeRequiresNewUntil(
                            () -> clearStagingGeneration(failed.getId(), generation, deadlineNanos, clock),
                            deadlineNanos, clock);
                    processed++;
                }
                if (isUploadWriteWindowExpired(failed)
                        && !DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                    s3Service.deleteFile(key);
                    if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                        deferred = true;
                        break;
                    }
                    executeRequiresNewUntil(
                            () -> deleteFailedAssetById(failed.getId(), deadlineNanos, clock),
                            deadlineNanos, clock);
                    processed++;
                    log.info("[Asset] FAILED 업로드 GCS/DB 지연 정리 완료 - assetId: {}", failed.getId());
                }
            } catch (Exception e) {
                log.warn("[Asset] FAILED 업로드 GCS 지연 정리 재시도 실패 - assetId: {}, error: {}",
                        failed.getId(), e.getMessage());
                if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                    deferred = true;
                    break;
                }
            }
        }
        return new BoundedMaintenanceResult(processed, deferred);
    }

    private BoundedMaintenanceResult reconcileActiveStagingCleanups(
            int batchSize, long deadlineNanos, java.util.function.LongSupplier clock) {
        if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
            return new BoundedMaintenanceResult(0, true);
        }
        List<Asset> fetched = executeRequiresNewUntil(
                () -> assetRepository.findByStagingObjectKeyIsNotNullOrderByIdAsc(
                        org.springframework.data.domain.PageRequest.of(0, batchSize + 1)),
                deadlineNanos, clock);
        if (fetched == null || fetched.isEmpty()) {
            return new BoundedMaintenanceResult(0, false);
        }
        boolean hasMore = fetched.size() > batchSize;
        List<Asset> stagingAssets = hasMore ? fetched.subList(0, batchSize) : fetched;
        int processed = 0;
        boolean deferred = hasMore;
        for (Asset asset : stagingAssets) {
            if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                deferred = true;
                break;
            }
            if (asset.getStatus() != AssetStatus.ACTIVE) {
                continue;
            }
            String key = asset.getStagingObjectKey();
            Long generation = asset.getStagingGeneration();
            if (key == null) {
                continue;
            }
            try (var gcsScope = com.proovy.global.infra.gcs.GcsDeadlineContext.scope(deadlineNanos, clock)) {
                if (generation != null) {
                    s3Service.deleteFile(key, generation);
                    if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                        deferred = true;
                        break;
                    }
                    executeRequiresNewUntil(
                            () -> clearStagingGeneration(asset.getId(), generation, deadlineNanos, clock),
                            deadlineNanos, clock);
                    processed++;
                }
                if (isUploadWriteWindowExpired(asset)
                        && !DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                    s3Service.deleteFile(key);
                    if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                        deferred = true;
                        break;
                    }
                    executeRequiresNewUntil(
                            () -> clearStagingTracking(asset.getId(), key, deadlineNanos, clock),
                            deadlineNanos, clock);
                    processed++;
                    log.info("[Asset] ACTIVE 만료 staging GCS 정리 완료 - assetId: {}", asset.getId());
                }
            } catch (Exception e) {
                log.warn("[Asset] ACTIVE staging GCS 정리 재시도 실패 - assetId: {}, error: {}",
                        asset.getId(), e.getMessage());
                if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                    deferred = true;
                    break;
                }
            }
        }
        return new BoundedMaintenanceResult(processed, deferred);
    }

    private static boolean isUploadWriteWindowExpired(Asset asset) {
        LocalDateTime expiresAt = asset.getUploadExpiresAt();
        return expiresAt == null || !expiresAt.isAfter(LocalDateTime.now());
    }

    private void deleteObjectWithOptionalGeneration(String s3Key, Long generation) {
        if (generation != null) {
            s3Service.deleteFile(s3Key, generation);
        } else {
            s3Service.deleteFile(s3Key);
        }
    }

    private <T> T executeRequiresNew(Supplier<T> work) {
        return executeRequiresNewUntil(work, Long.MAX_VALUE, null);
    }

    private <T> T executeRequiresNewUntil(Supplier<T> work,
                                          long deadlineNanos,
                                          java.util.function.LongSupplier clock) {
        if (DbDeadlineSupport.isBounded(deadlineNanos)) {
            DbDeadlineSupport.requireRemainingMs(
                    deadlineNanos, clock, DEFAULT_OCR_TIMEOUT_BUDGET_MS);
        }
        if (transactionManager != null) {
            TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
            requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return requiresNew.execute(status -> {
                if (DbDeadlineSupport.isBounded(deadlineNanos)) {
                    DbDeadlineSupport.applyToEntityManager(
                            entityManager, deadlineNanos, clock, DEFAULT_OCR_TIMEOUT_BUDGET_MS);
                }
                return work.get();
            });
        }
        return work.get();
    }

    private boolean markPendingAssetFailed(Long assetId, String stagingKey, Long stagingGeneration) {
        LocalDateTime now = LocalDateTime.now();
        return assetRepository.findById(assetId)
                .filter(pending -> pending.getStatus() == AssetStatus.PENDING)
                // 검증 도중 동시 도착한 구버전 무토큰/무lease 승격 intent나 활성 신규 lease를 훼손하지 않는다.
                .filter(pending -> !isLegacyTokenlessPromotionIntent(pending))
                .filter(pending -> pending.getPromotionClaimedUntil() == null
                        || pending.getPromotionClaimedUntil().isBefore(now))
                .map(pending -> {
                    pending.markUploadFailed(stagingKey, stagingGeneration);
                    assetRepository.saveAndFlush(pending);
                    return true;
                })
                .orElse(false);
    }

    private boolean clearPendingConfirmedKey(
            Long assetId, String expectedKey, long deadlineNanos, java.util.function.LongSupplier clock) {
        return assetRepository.findById(assetId)
                .filter(asset -> expectedKey.equals(asset.getPendingConfirmedObjectKey()))
                .filter(asset -> !(asset.getStatus() == AssetStatus.ACTIVE && expectedKey.equals(asset.getObjectKey())))
                .map(asset -> {
                    applyAssetMutationDeadline(deadlineNanos, clock);
                    asset.clearPendingConfirmedObjectKey();
                    assetRepository.saveAndFlush(asset);
                    return true;
                })
                .orElse(false);
    }

    private boolean clearStagingGeneration(Long assetId, Long expectedGeneration) {
        return clearStagingGeneration(assetId, expectedGeneration, Long.MAX_VALUE, null);
    }

    private boolean clearStagingGeneration(
            Long assetId, Long expectedGeneration, long deadlineNanos, java.util.function.LongSupplier clock) {
        return assetRepository.findById(assetId)
                .filter(asset -> expectedGeneration.equals(asset.getStagingGeneration()))
                .map(asset -> {
                    applyAssetMutationDeadline(deadlineNanos, clock);
                    asset.clearStagingGeneration();
                    assetRepository.saveAndFlush(asset);
                    return true;
                })
                .orElse(false);
    }

    private boolean clearStagingTracking(Long assetId, String expectedKey) {
        return clearStagingTracking(assetId, expectedKey, Long.MAX_VALUE, null);
    }

    private boolean clearStagingTracking(
            Long assetId, String expectedKey, long deadlineNanos, java.util.function.LongSupplier clock) {
        return assetRepository.findById(assetId)
                .filter(asset -> expectedKey.equals(asset.getStagingObjectKey()))
                .map(asset -> {
                    applyAssetMutationDeadline(deadlineNanos, clock);
                    asset.clearStagingCleanupTracking();
                    assetRepository.saveAndFlush(asset);
                    return true;
                })
                .orElse(false);
    }

    private boolean isActiveAssetWriteWindowExpired(Long assetId) {
        return assetRepository.findById(assetId)
                .filter(AssetsServiceImpl::isUploadWriteWindowExpired)
                .isPresent();
    }

    private boolean isFailedAssetWriteWindowExpired(Long assetId) {
        return assetRepository.findById(assetId)
                .filter(failed -> failed.getStatus() == AssetStatus.FAILED)
                .map(AssetsServiceImpl::isUploadWriteWindowExpired)
                .orElse(false);
    }

    private boolean deleteFailedAssetById(Long assetId) {
        return deleteFailedAssetById(assetId, Long.MAX_VALUE, null);
    }

    private boolean deleteFailedAssetById(
            Long assetId, long deadlineNanos, java.util.function.LongSupplier clock) {
        return assetRepository.findById(assetId)
                .filter(failed -> failed.getStatus() == AssetStatus.FAILED)
                .map(failed -> {
                    applyAssetMutationDeadline(deadlineNanos, clock);
                    assetRepository.delete(failed);
                    assetRepository.flush();
                    return true;
                })
                .orElse(false);
    }

    private void applyAssetMutationDeadline(long deadlineNanos, java.util.function.LongSupplier clock) {
        if (DbDeadlineSupport.isBounded(deadlineNanos)) {
            DbDeadlineSupport.applyToEntityManager(entityManager, deadlineNanos, clock, DEFAULT_OCR_TIMEOUT_BUDGET_MS);
        }
    }
}
