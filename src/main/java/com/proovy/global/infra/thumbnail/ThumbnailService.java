package com.proovy.global.infra.thumbnail;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.entity.AssetThumbnailJob;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.repository.AssetThumbnailJobRepository;
import com.proovy.domain.asset.service.AssetContentValidator;
import com.proovy.domain.asset.service.PdfIsolationRunner;
import com.proovy.domain.asset.service.StorageCleanupOutboxService;
import com.proovy.domain.note.repository.NoteRepository;
import com.proovy.global.maintenance.DbDeadlineSupport;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.gcs.GcsService;
import com.proovy.global.response.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Iterator;
import java.util.concurrent.Semaphore;

@Slf4j
@Service
public class ThumbnailService {

    private final GcsService s3Service;
    private final AssetRepository assetRepository;
    private final NoteRepository noteRepository;
    private final StorageCleanupOutboxService storageCleanupOutboxService;
    private final AssetThumbnailJobRepository thumbnailJobRepository;
    private final ApplicationContext applicationContext;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    @Autowired
    public ThumbnailService(GcsService s3Service,
                            AssetRepository assetRepository,
                            NoteRepository noteRepository,
                            StorageCleanupOutboxService storageCleanupOutboxService,
                            AssetThumbnailJobRepository thumbnailJobRepository,
                            ApplicationContext applicationContext) {
        this.s3Service = s3Service;
        this.assetRepository = assetRepository;
        this.noteRepository = noteRepository;
        this.storageCleanupOutboxService = storageCleanupOutboxService;
        this.thumbnailJobRepository = thumbnailJobRepository;
        this.applicationContext = applicationContext;
    }

    public ThumbnailService(GcsService s3Service,
                            AssetRepository assetRepository,
                            NoteRepository noteRepository,
                            StorageCleanupOutboxService storageCleanupOutboxService,
                            ApplicationContext applicationContext) {
        this(s3Service, assetRepository, noteRepository, storageCleanupOutboxService, null, applicationContext);
    }

    public ThumbnailService(GcsService s3Service,
                            AssetRepository assetRepository,
                            ApplicationContext applicationContext) {
        this(s3Service, assetRepository, null, null, null, applicationContext);
    }

    @Value("${gcs.bucket}")
    private String bucketName;

    private static final int THUMBNAIL_WIDTH = 400;
    private static final int THUMBNAIL_HEIGHT = 400;
    private static final float THUMBNAIL_QUALITY = 0.85f;
    private static final int PDF_DPI = 150;
    private static final int MAX_PDF_RENDER_EDGE_PX = 2048;
    private static final long MAX_PDF_RENDER_PIXELS = 4_194_304L; // 2048 * 2048
    private static final int MAX_CONCURRENT_THUMBNAIL_RENDERS = 2;
    private static final long MAX_PDF_MEMORY_BYTES = 32L * 1024 * 1024;
    private static final long MAX_FILE_SIZE_BYTES = 50 * 1024 * 1024; // 50MB 제한
    private final Semaphore renderPermits = new Semaphore(MAX_CONCURRENT_THUMBNAIL_RENDERS);

    /**
     * 셀프 프록시 주입 (트랜잭션 AOP 적용용)
     */
    private ThumbnailService getSelf() {
        return applicationContext.getBean(ThumbnailService.class);
    }

    /**
     * 썸네일 생성 (동기) - 이미지 전용
     * 빠른 응답을 위해 이미지는 동기적으로 처리
     */
    public String generateThumbnailSync(String s3Key, String mimeType) {
        try {
            log.info("[Thumbnail] 썸네일 생성 시작 (동기) - s3Key: {}, mimeType: {}", s3Key, mimeType);

            if (!mimeType.startsWith("image/")) {
                log.warn("[Thumbnail] 동기 처리는 이미지만 지원 - mimeType: {}", mimeType);
                return null;
            }

            // 1. 원본 파일 직접 읽기 (private 버킷 지원)
            byte[] fileBytes = readFileWithSizeCheck(s3Key);
            return generateThumbnailSync(fileBytes, s3Key, mimeType);

        } catch (Exception e) {
            log.error("[Thumbnail] 썸네일 생성 실패 (동기) - s3Key: {}, error: {}", s3Key, e.getMessage(), e);
            return null;
        }
    }

    /**
     * 이미 검증·고정된 이미지 바이트로 동기 썸네일 생성 (mutable key 재조회 방지)
     */
    public String generateThumbnailSync(byte[] fileBytes, String s3Key, String mimeType) {
        try {
            log.info("[Thumbnail] 썸네일 생성 시작 (동기, 검증 바이트) - s3Key: {}, mimeType: {}", s3Key, mimeType);

            if (mimeType == null || !mimeType.startsWith("image/")) {
                log.warn("[Thumbnail] 동기 처리는 이미지만 지원 - mimeType: {}", mimeType);
                return null;
            }
            if (fileBytes == null || fileBytes.length == 0 || fileBytes.length > MAX_FILE_SIZE_BYTES) {
                throw new BusinessException(ErrorCode.ASSET4002);
            }

            // 1. 썸네일 생성 (디코딩 전 픽셀 상한 preflight 포함)
            byte[] thumbnailBytes = createImageThumbnail(fileBytes);

            // 2. 썸네일 S3 키 생성
            //    확정(/confirmed/) 키에서 파생되는 동기 썸네일은 DB 안전망 선행 영속화가 보장된 tracked 네임스페이스(_t2_thumb.jpg)를 사용한다.
            String thumbnailS3Key = StorageCleanupOutboxService.isConfirmedObjectKey(s3Key)
                    ? generateTrackedThumbnailS3Key(s3Key, null)
                    : generateThumbnailS3Key(s3Key);

            // 3. 썸네일 S3 업로드
            try (InputStream thumbnailStream = new ByteArrayInputStream(thumbnailBytes)) {
                s3Service.uploadFile(thumbnailS3Key, thumbnailStream,
                        thumbnailBytes.length, "image/jpeg");
            }

            log.info("[Thumbnail] 썸네일 생성 완료 (동기) - thumbnailS3Key: {}", thumbnailS3Key);
            return thumbnailS3Key;

        } catch (Exception e) {
            log.error("[Thumbnail] 썸네일 생성 실패 (동기) - s3Key: {}, error: {}", s3Key, e.getMessage(), e);
            return null;
        }
    }

    private static final int ASYNC_THUMB_PRIMARY_SAFETY_MINUTES = 2;
    private static final int ASYNC_THUMB_FOLLOWUP_SAFETY_MINUTES = 10;
    private static final int THUMBNAIL_JOB_LEASE_SECONDS = 180;
    private static final long THUMBNAIL_JOB_BASE_RETRY_SECONDS = 60L;
    private static final long THUMBNAIL_JOB_MAX_RETRY_SECONDS = 900L;
    public static final int DEFAULT_THUMBNAIL_JOBS_PER_RUN = 20;
    public static final long DEFAULT_THUMBNAIL_TIME_BUDGET_MS = 30_000L;

    public record AsyncThumbnailSafetyHandle(Long primaryOutboxId, Long followUpOutboxId) {
    }

    public record ClaimedThumbnailJob(Long jobId, Long assetId, String claimToken, int generation, int attempts) {
    }

    public record ThumbnailBatchResult(int processed, int exhaustedMarkedFailed, boolean deferred) {
    }

    /**
     * confirmUpload 트랜잭션 안에서 비동기 PDF 썸네일 생성 의도를 영속 작업 테이블에 기록한다.
     * 커밋 직후 인스턴스가 SIGTERM/종료되더라도 유지보수 Job 또는 워커가 썸네일 생성을 재개할 수 있게 한다.
     */
    @Transactional
    public void enqueuePdfThumbnailJobInCurrentTx(Long assetId) {
        if (thumbnailJobRepository == null || assetId == null) {
            return;
        }
        thumbnailJobRepository.enqueueIfAbsent(
                assetId,
                AssetThumbnailJob.DEFAULT_MAX_ATTEMPTS,
                java.time.LocalDateTime.now());
    }

    /**
     * 미완료·만료 lease 상태의 영속 PDF 썸네일 작업을 bounded 개수·시간 예산 내에서 동기적으로 재개한다.
     */
    public int processDueThumbnailJobs() {
        return processDueThumbnailJobs(DEFAULT_THUMBNAIL_JOBS_PER_RUN, DEFAULT_THUMBNAIL_TIME_BUDGET_MS);
    }

    public int processDueThumbnailJobs(int maxJobs, long timeBudgetMs) {
        return processDueThumbnailJobsBounded(maxJobs, timeBudgetMs, System::nanoTime).processed();
    }

    public ThumbnailBatchResult processDueThumbnailJobsBounded(int maxJobs, long timeBudgetMs) {
        return processDueThumbnailJobsBounded(maxJobs, timeBudgetMs, System::nanoTime);
    }

    public ThumbnailBatchResult processDueThumbnailJobsBounded(
            int maxJobs, long timeBudgetMs, java.util.function.LongSupplier nanoTimeSupplier) {
        if (thumbnailJobRepository == null) {
            return new ThumbnailBatchResult(0, 0, false);
        }
        int boundedMaxJobs = Math.max(1, maxJobs);
        long boundedBudgetMs = Math.max(1L, timeBudgetMs);
        long deadlineNanos = nanoTimeSupplier.getAsLong()
                + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(boundedBudgetMs);

        // 반복 크래시로 max_attempts를 모두 소진한 만료 RUNNING 작업을 bounded 배치로 FAILED 확정한다.
        long reapRemainingMs = remainingBudgetMs(deadlineNanos, nanoTimeSupplier);
        if (reapRemainingMs <= 0L) {
            return new ThumbnailBatchResult(0, 0, true);
        }
        int exhausted = 0;
        java.util.List<AssetThumbnailJob> dueJobs;
        try {
            exhausted = getSelf().reapExhaustedExpiredThumbnailJobs(boundedMaxJobs, deadlineNanos, nanoTimeSupplier);
            if (isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                return new ThumbnailBatchResult(0, exhausted, true);
            }
            dueJobs = getSelf().findDueThumbnailJobs(boundedMaxJobs + 1, deadlineNanos, nanoTimeSupplier);
        } catch (RuntimeException failure) {
            if (DbDeadlineSupport.isBudgetExhaustion(failure, deadlineNanos, nanoTimeSupplier)) {
                return new ThumbnailBatchResult(0, exhausted, true);
            }
            throw failure;
        }
        boolean deferred = exhausted >= boundedMaxJobs;
        boolean hasMoreBeyondBatch = dueJobs.size() > boundedMaxJobs;
        java.util.List<AssetThumbnailJob> slice = hasMoreBeyondBatch
                ? dueJobs.subList(0, boundedMaxJobs)
                : dueJobs;

        int processed = 0;
        deferred |= hasMoreBeyondBatch;
        for (int i = 0; i < slice.size(); i++) {
            if (nanoTimeSupplier.getAsLong() >= deadlineNanos) {
                log.info("[Thumbnail] 시간 예산 도달로 잔여 썸네일 작업 재개를 다음 주기로 이월 - processed: {}, remainingInBatch: {}",
                        processed, slice.size() - i);
                deferred = true;
                break;
            }
            try {
                if (executeDurableThumbnailJob(slice.get(i).getId(), deadlineNanos, nanoTimeSupplier)) {
                    processed++;
                }
            } catch (RuntimeException failure) {
                if (!DbDeadlineSupport.isBudgetExhaustion(failure, deadlineNanos, nanoTimeSupplier)) {
                    throw failure;
                }
                deferred = true;
                break;
            }
            if (nanoTimeSupplier.getAsLong() >= deadlineNanos) {
                log.info("[Thumbnail] 항목 실행 후 시간 예산 초과 감지 (다음 주기 이월 표시) - processed: {}, index: {}/{}",
                        processed, i + 1, slice.size());
                deferred = true;
                break;
            }
        }
        return new ThumbnailBatchResult(processed, exhausted, deferred);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public java.util.List<AssetThumbnailJob> findDueThumbnailJobs(
            int limit, long deadlineNanos, java.util.function.LongSupplier clock) {
        applyDbDeadline(deadlineNanos, clock);
        return thumbnailJobRepository.findDueJobs(java.time.LocalDateTime.now(), limit);
    }

    private static long remainingBudgetMs(long deadlineNanos, java.util.function.LongSupplier nanoTimeSupplier) {
        if (deadlineNanos == Long.MAX_VALUE) {
            return DEFAULT_THUMBNAIL_TIME_BUDGET_MS;
        }
        long remainingNanos = deadlineNanos - nanoTimeSupplier.getAsLong();
        if (remainingNanos <= 0L) {
            return 0L;
        }
        return Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remainingNanos));
    }

    private static boolean isDeadlineExceeded(long deadlineNanos, java.util.function.LongSupplier nanoTimeSupplier) {
        return deadlineNanos != Long.MAX_VALUE && nanoTimeSupplier != null && nanoTimeSupplier.getAsLong() >= deadlineNanos;
    }

    /**
     * 단일 영속 썸네일 작업을 동기적으로 선점·실행한다 (유지보수 Job·워커 재개 공용 진입점).
     */
    public boolean executeDurableThumbnailJob(Long jobId) {
        return executeDurableThumbnailJob(jobId, Long.MAX_VALUE, System::nanoTime);
    }

    public boolean executeDurableThumbnailJob(Long jobId, long deadlineNanos,
                                              java.util.function.LongSupplier nanoTimeSupplier) {
        if (thumbnailJobRepository == null || jobId == null) {
            return false;
        }
        if (isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
            return false;
        }
        ClaimedThumbnailJob claimed = getSelf().claimThumbnailJobById(jobId, deadlineNanos, nanoTimeSupplier);
        if (claimed == null) {
            return false;
        }
        executeClaimedThumbnailJob(claimed, deadlineNanos, nanoTimeSupplier);
        return true;
    }

    /**
     * 이미 선점한 {@link ClaimedThumbnailJob}을 실행한다 (테스트에서 lease 만료·재개 경합을 결정적으로 검증할 때도 사용).
     */
    public void executeClaimedThumbnailJob(ClaimedThumbnailJob claimed) {
        executeClaimedThumbnailJob(claimed, Long.MAX_VALUE, System::nanoTime);
    }

    public void executeClaimedThumbnailJob(ClaimedThumbnailJob claimed, long deadlineNanos,
                                           java.util.function.LongSupplier nanoTimeSupplier) {
        if (claimed == null || isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
            return;
        }
        Asset asset = deadlineNanos == Long.MAX_VALUE
                ? assetRepository.findById(claimed.assetId()).orElse(null)
                : getSelf().findClaimedAsset(claimed.assetId(), deadlineNanos, nanoTimeSupplier);
        if (asset == null || asset.getStatus() != AssetStatus.ACTIVE) {
            if (!isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                getSelf().deleteThumbnailJobIfOwned(
                        claimed.jobId(), claimed.claimToken(), claimed.generation(), deadlineNanos, nanoTimeSupplier);
            }
            return;
        }
        if (asset.getThumbnailObjectKey() != null && !asset.getThumbnailObjectKey().isBlank()) {
            if (!isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                getSelf().markThumbnailJobSucceeded(
                        claimed.jobId(), claimed.claimToken(), claimed.generation(), deadlineNanos, nanoTimeSupplier);
            }
            return;
        }
        executeThumbnailPipeline(asset.getId(), asset.getObjectKey(), asset.getMimeType(),
                claimed, deadlineNanos, nanoTimeSupplier);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Asset findClaimedAsset(Long assetId, long deadlineNanos, java.util.function.LongSupplier clock) {
        applyDbDeadline(deadlineNanos, clock);
        return assetRepository.findById(assetId).orElse(null);
    }

    /**
     * 썸네일 생성 (비동기) - PDF 전용
     * - PDF: 첫 페이지를 이미지로 변환 후 리사이즈
     * - 영속 작업 행이 존재하는 경우 원자적 lease 선점(token + generation) 후 실행하고, 중단 시 유지보수 Job이 이어받는다.
     */
    @Async
    public void generateThumbnailAsync(Long assetId, String s3Key, String mimeType) {
        ClaimedThumbnailJob claimedJob = null;
        if (thumbnailJobRepository != null) {
            var existingJob = thumbnailJobRepository.findByAssetId(assetId);
            if (existingJob.isPresent()) {
                if (existingJob.get().getStatus() == AssetThumbnailJob.Status.SUCCEEDED) {
                    log.debug("[Thumbnail] 이미 완료된 영속 썸네일 작업 스킵 - assetId: {}", assetId);
                    return;
                }
                claimedJob = getSelf().claimThumbnailJobByAssetId(assetId);
                if (claimedJob == null) {
                    log.debug("[Thumbnail] 다른 워커가 영속 썸네일 작업을 선점 중이거나 이미 완료함 - assetId: {}", assetId);
                    return;
                }
            }
        }
        executeThumbnailPipeline(assetId, s3Key, mimeType, claimedJob, Long.MAX_VALUE, System::nanoTime);
    }

    private void executeThumbnailPipeline(Long assetId, String s3Key, String mimeType,
                                          ClaimedThumbnailJob claimedJob,
                                          long deadlineNanos,
                                          java.util.function.LongSupplier nanoTimeSupplier) {
        String thumbnailS3Key = null;
        AsyncThumbnailSafetyHandle safetyHandle = null;
        boolean uploadEntered = false;
        boolean uploadUncertain = false;
        boolean linkPhaseEntered = false;
        try {
            log.info("[Thumbnail] 썸네일 생성 시작 - assetId: {}, s3Key: {}, mimeType: {}",
                    assetId, s3Key, mimeType);

            if (isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                throw new BusinessException(ErrorCode.COMMON500);
            }

            // 1. 원본 파일 직접 읽기 (private 버킷 지원, 남은 wall-clock 예산을 GCS 메타·스트림에 전파)
            byte[] fileBytes;
            try (var gcsReadScope = com.proovy.global.infra.gcs.GcsDeadlineContext.scope(
                    deadlineNanos, nanoTimeSupplier)) {
                fileBytes = readFileWithSizeCheck(s3Key);
            }

            // 2. 썸네일 생성 (남은 시간 예산 내에서 permit 대기 및 PDF 격리 워커 실행)
            long renderBudgetMs = remainingBudgetMs(deadlineNanos, nanoTimeSupplier);
            if (renderBudgetMs <= 0L) {
                throw new BusinessException(ErrorCode.COMMON500);
            }
            byte[] thumbnailBytes;
            if ("application/pdf".equals(mimeType)) {
                thumbnailBytes = createPdfThumbnail(fileBytes, renderBudgetMs);
            } else if (mimeType != null && mimeType.startsWith("image/")) {
                thumbnailBytes = createImageThumbnail(fileBytes);
            } else {
                log.warn("[Thumbnail] 지원하지 않는 파일 형식 - assetId: {}, mimeType: {}",
                        assetId, mimeType);
                if (claimedJob != null && !isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                    getSelf().recordThumbnailJobFailure(
                            claimedJob.jobId(), claimedJob.claimToken(), claimedJob.generation(), true,
                            "Unsupported mime type: " + mimeType, claimedJob.attempts(),
                            deadlineNanos, nanoTimeSupplier);
                }
                return;
            }

            if (isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                throw new BusinessException(ErrorCode.COMMON500);
            }

            // 4. 시도별 고유 tracked 썸네일 S3 키 생성 및 Note -> ThumbnailJob 잠금 순서 하에
            //    절대 deadline 누적 DB lock/statement timeout + lease/token/generation 소유권 검증 + 2단계 안전망 outbox 등록
            String attemptSuffix = java.util.UUID.randomUUID().toString().substring(0, 8);
            thumbnailS3Key = generateTrackedThumbnailS3Key(s3Key, attemptSuffix);
            safetyHandle = (claimedJob != null || deadlineNanos != Long.MAX_VALUE)
                    ? getSelf().claimAsyncThumbnailSafetyHandle(
                            assetId, thumbnailS3Key, claimedJob, deadlineNanos, nanoTimeSupplier)
                    : getSelf().claimAsyncThumbnailSafetyHandle(assetId, thumbnailS3Key);
            if (safetyHandle == null && noteRepository != null) {
                log.info("[Thumbnail] 자산이 이미 삭제/비활성 상태라 썸네일 업로드를 중단 - assetId: {}", assetId);
                if (claimedJob != null && !isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                    getSelf().deleteThumbnailJobIfOwned(
                            claimedJob.jobId(), claimedJob.claimToken(), claimedJob.generation(),
                            deadlineNanos, nanoTimeSupplier);
                }
                return;
            }

            // 4.5. 외부 GCS 쓰기 직전 펜스: deadline + lease/token/generation·outbox·pending 소유권이 모두 유효해야만 업로드한다.
            if (isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                throw new BusinessException(ErrorCode.COMMON500);
            }
            boolean attemptValid = deadlineNanos != Long.MAX_VALUE
                    ? getSelf().verifyAsyncThumbnailAttemptStillValid(
                            assetId, thumbnailS3Key, safetyHandle, claimedJob, deadlineNanos, nanoTimeSupplier)
                    : isAsyncThumbnailAttemptStillValid(assetId, thumbnailS3Key, safetyHandle, claimedJob);
            if (!attemptValid) {
                log.info("[Thumbnail] 썸네일 업로드 직전 펜스 불일치로 중단 - assetId: {}, thumbnailS3Key: {}",
                        assetId, thumbnailS3Key);
                if (claimedJob != null && !isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                    getSelf().recordThumbnailJobFailure(
                            claimedJob.jobId(), claimedJob.claimToken(), claimedJob.generation(), false,
                            "Pre-write fence mismatch", claimedJob.attempts(), deadlineNanos, nanoTimeSupplier);
                }
                return;
            }
            // intent/pre-write 검사 중 deadline이 지난 경우 외부 업로드를 시작하지 않는다.
            if (isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                throw new BusinessException(ErrorCode.COMMON500);
            }

            // 5. 썸네일 S3 업로드 (실패 시 정리 여유 예산을 남긴 절대 deadline을 실제 GCS 쓰기/스트림/재시도에 전파)
            long uploadDeadlineNanos = reserveCleanupMargin(deadlineNanos, nanoTimeSupplier);
            uploadEntered = true;
            try (var gcsUploadScope = com.proovy.global.infra.gcs.GcsDeadlineContext.scope(
                    uploadDeadlineNanos, nanoTimeSupplier);
                 InputStream thumbnailStream = new ByteArrayInputStream(thumbnailBytes)) {
                s3Service.uploadFile(thumbnailS3Key, thumbnailStream,
                        thumbnailBytes.length, "image/jpeg");
            } catch (Exception uploadEx) {
                uploadUncertain = true;
                throw uploadEx;
            }

            // 6. 링크 직전 deadline 재검사 + 절대 deadline 누적 DB lock/statement timeout 적용
            //    (이미 업로드된 키가 deadline 초과로 링크를 못 하더라도 uploadEntered=true이므로 per-attempt outbox로 안전 수거)
            if (isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                throw new BusinessException(ErrorCode.COMMON500);
            }
            linkPhaseEntered = true;
            if (claimedJob != null || deadlineNanos != Long.MAX_VALUE) {
                getSelf().updateAssetThumbnail(
                        assetId,
                        thumbnailS3Key,
                        safetyHandle != null ? safetyHandle.primaryOutboxId() : null,
                        safetyHandle != null ? safetyHandle.followUpOutboxId() : null,
                        claimedJob,
                        deadlineNanos,
                        nanoTimeSupplier);
            } else {
                getSelf().updateAssetThumbnail(
                        assetId,
                        thumbnailS3Key,
                        safetyHandle != null ? safetyHandle.primaryOutboxId() : null,
                        safetyHandle != null ? safetyHandle.followUpOutboxId() : null);
            }

            log.info("[Thumbnail] 썸네일 생성 완료 - assetId: {}, thumbnailS3Key: {}",
                    assetId, thumbnailS3Key);

        } catch (Exception e) {
            boolean bounded = DbDeadlineSupport.isBounded(deadlineNanos);
            boolean budgetExpired = isDeadlineExceeded(deadlineNanos, nanoTimeSupplier);
            if (thumbnailS3Key != null) {
                if (linkPhaseEntered) {
                    // 커밋 응답 유실(TransactionSystemException 등)로 DB에는 이미 ACTIVE 썸네일 연결이
                    // 커밋됐을 수 있으므로 절대 직접 GCS 삭제하지 않고 outbox 워커(ACTIVE 확인 게이트)에 위임한다.
                    // 반면 lease 상실(ASSET4091)로 실패한 지연 워커가 올린 자기 시도 키는 outbox 워커가 안전하게 수거하며
                    // 승자 워커의 썸네일 키는 건드리지 않는다.
                    if (storageCleanupOutboxService != null) {
                        if (!budgetExpired) {
                            try {
                                if (bounded) {
                                    storageCleanupOutboxService.enqueueRequiresNewUntil(
                                            thumbnailS3Key, null, java.time.LocalDateTime.now(),
                                            deadlineNanos, nanoTimeSupplier);
                                } else {
                                    storageCleanupOutboxService.enqueueRequiresNew(
                                            thumbnailS3Key, null, java.time.LocalDateTime.now());
                                }
                            } catch (Exception outboxEx) {
                                log.warn("[Thumbnail] 즉시 수거 outbox 등록이 남은 예산 내 실패 (선행 durable primary/followUp outbox로 복구) - assetId: {}, error: {}",
                                        assetId, outboxEx.getMessage());
                            }
                        } else {
                            log.info("[Thumbnail] 단계 예산 소진으로 즉시 outbox 추가 등록 생략 (선행 durable primary/followUp outbox 유지) - assetId: {}, key: {}",
                                    assetId, thumbnailS3Key);
                        }
                    } else if (!bounded && assetRepository != null
                            && !assetRepository.existsByStatusAndThumbnailObjectKey(AssetStatus.ACTIVE, thumbnailS3Key)) {
                        safeDirectDeleteThumbnail(assetId, thumbnailS3Key);
                    }
                } else if (uploadUncertain || uploadEntered) {
                    // 업로드 실패/불명확 시 기존 지연 안전망(primary/followUp)은 단축·삭제하지 않고 보존한 채
                    // 남은 예산이 있으면 즉시 수거용 outbox 행만 별도 등록하고, 예산 소진 시에는 선행 durable outbox에 위임한다.
                    if (storageCleanupOutboxService != null) {
                        if (!budgetExpired) {
                            try {
                                if (bounded) {
                                    storageCleanupOutboxService.enqueueRequiresNewUntil(
                                            thumbnailS3Key, null, java.time.LocalDateTime.now(),
                                            deadlineNanos, nanoTimeSupplier);
                                } else {
                                    storageCleanupOutboxService.enqueueRequiresNew(
                                            thumbnailS3Key, null, java.time.LocalDateTime.now());
                                }
                            } catch (Exception outboxEx) {
                                log.warn("[Thumbnail] 업로드 불명확 즉시 outbox 등록이 남은 예산 내 실패 (선행 durable primary/followUp outbox로 복구) - assetId: {}, error: {}",
                                        assetId, outboxEx.getMessage());
                            }
                        } else {
                            log.info("[Thumbnail] 단계 예산 소진으로 업로드 불명확 즉시 outbox 등록 생략 (선행 durable primary/followUp outbox 유지) - assetId: {}, key: {}",
                                    assetId, thumbnailS3Key);
                        }
                    } else if (!bounded) {
                        safeDirectDeleteThumbnail(assetId, thumbnailS3Key);
                    }
                }
            }
            if (claimedJob != null) {
                if (isDeadlineExceeded(deadlineNanos, nanoTimeSupplier)) {
                    log.info("[Thumbnail] 단계 예산 소진으로 영속 작업 상태 갱신 생략 (claimed_until TTL 만료 후 자동 재시도) - assetId: {}, jobId: {}",
                            assetId, claimedJob.jobId());
                } else {
                    try {
                        boolean alreadyLinkedByThisAttempt = linkPhaseEntered
                                && thumbnailS3Key != null
                                && assetRepository != null
                                && (bounded
                                        ? getSelf().isLinkedThumbnail(thumbnailS3Key, deadlineNanos, nanoTimeSupplier)
                                        : assetRepository.existsByStatusAndThumbnailObjectKey(
                                                AssetStatus.ACTIVE, thumbnailS3Key));
                        if (alreadyLinkedByThisAttempt) {
                            getSelf().markThumbnailJobSucceeded(
                                    claimedJob.jobId(), claimedJob.claimToken(), claimedJob.generation(),
                                    deadlineNanos, nanoTimeSupplier);
                        } else {
                            boolean terminal = isTerminalThumbnailFailure(e);
                            getSelf().recordThumbnailJobFailure(
                                    claimedJob.jobId(), claimedJob.claimToken(), claimedJob.generation(), terminal,
                                    e.getMessage(), claimedJob.attempts(), deadlineNanos, nanoTimeSupplier);
                        }
                    } catch (Exception jobUpdateEx) {
                        log.warn("[Thumbnail] 영속 썸네일 작업 상태 갱신 실패 (TTL 만료 후 자동 재시도) - assetId: {}, jobId: {}, error: {}",
                                assetId, claimedJob.jobId(), jobUpdateEx.getMessage());
                    }
                }
            }
            log.error("[Thumbnail] 썸네일 생성 실패 - assetId: {}, error: {}",
                    assetId, e.getMessage(), e);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public boolean isLinkedThumbnail(String thumbnailKey, long deadlineNanos,
                                     java.util.function.LongSupplier clock) {
        applyDbDeadline(deadlineNanos, clock);
        return assetRepository.existsByStatusAndThumbnailObjectKey(AssetStatus.ACTIVE, thumbnailKey);
    }

    private static long reserveCleanupMargin(long deadlineNanos, java.util.function.LongSupplier clock) {
        if (!DbDeadlineSupport.isBounded(deadlineNanos)) {
            return Long.MAX_VALUE;
        }
        long remMs = remainingBudgetMs(deadlineNanos, clock);
        if (remMs < 100L) {
            return deadlineNanos;
        }
        long reserveMs = Math.min(50L, remMs / 4L);
        return deadlineNanos - java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(reserveMs);
    }

    private static boolean isTerminalThumbnailFailure(Exception e) {
        if (e instanceof BusinessException be) {
            ErrorCode code = be.getErrorCode();
            return code == ErrorCode.ASSET4001 || code == ErrorCode.ASSET4002 || code == ErrorCode.ASSET4041;
        }
        return false;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int reapExhaustedExpiredThumbnailJobs() {
        return reapExhaustedExpiredThumbnailJobs(
                DEFAULT_THUMBNAIL_JOBS_PER_RUN, Long.MAX_VALUE, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int reapExhaustedExpiredThumbnailJobs(int batchSize, long remainingBudgetMs) {
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                Math.max(1L, remainingBudgetMs));
        return reapExhaustedExpiredThumbnailJobs(batchSize, deadlineNanos, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int reapExhaustedExpiredThumbnailJobs(int batchSize, long deadlineNanos,
                                                 java.util.function.LongSupplier clock) {
        if (thumbnailJobRepository == null) {
            return 0;
        }
        applyDbDeadline(deadlineNanos, clock);
        return thumbnailJobRepository.markExhaustedExpiredRunningJobsFailedBounded(
                java.time.LocalDateTime.now(), Math.max(1, batchSize));
    }

    private void applyDbDeadline(long deadlineNanos, java.util.function.LongSupplier clock) {
        DbDeadlineSupport.applyToEntityManager(
                entityManager, deadlineNanos, clock, DEFAULT_THUMBNAIL_TIME_BUDGET_MS);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimedThumbnailJob claimThumbnailJobByAssetId(Long assetId) {
        return claimThumbnailJobByAssetId(assetId, Long.MAX_VALUE, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimedThumbnailJob claimThumbnailJobByAssetId(Long assetId, long remainingBudgetMs) {
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                Math.max(1L, remainingBudgetMs));
        return claimThumbnailJobByAssetId(assetId, deadlineNanos, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimedThumbnailJob claimThumbnailJobByAssetId(Long assetId, long deadlineNanos,
                                                          java.util.function.LongSupplier clock) {
        if (thumbnailJobRepository == null || assetId == null) {
            return null;
        }
        applyDbDeadline(deadlineNanos, clock);
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        String token = java.util.UUID.randomUUID().toString();
        int updated = thumbnailJobRepository.claimByAssetIdIfDue(
                assetId, token, now, now.plusSeconds(THUMBNAIL_JOB_LEASE_SECONDS));
        if (updated == 0) {
            return null;
        }
        applyDbDeadline(deadlineNanos, clock);
        return thumbnailJobRepository.findByAssetId(assetId)
                .filter(j -> token.equals(j.getClaimToken()))
                .map(j -> new ClaimedThumbnailJob(
                        j.getId(), j.getAssetId(), token, j.getGeneration(), j.getAttempts()))
                .orElse(null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimedThumbnailJob claimThumbnailJobById(Long jobId) {
        return claimThumbnailJobById(jobId, Long.MAX_VALUE, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimedThumbnailJob claimThumbnailJobById(Long jobId, long remainingBudgetMs) {
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                Math.max(1L, remainingBudgetMs));
        return claimThumbnailJobById(jobId, deadlineNanos, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimedThumbnailJob claimThumbnailJobById(Long jobId, long deadlineNanos,
                                                     java.util.function.LongSupplier clock) {
        if (thumbnailJobRepository == null || jobId == null) {
            return null;
        }
        applyDbDeadline(deadlineNanos, clock);
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        String token = java.util.UUID.randomUUID().toString();
        int updated = thumbnailJobRepository.claimIfDue(
                jobId, token, now, now.plusSeconds(THUMBNAIL_JOB_LEASE_SECONDS));
        if (updated == 0) {
            return null;
        }
        applyDbDeadline(deadlineNanos, clock);
        return thumbnailJobRepository.findById(jobId)
                .filter(j -> token.equals(j.getClaimToken()))
                .map(j -> new ClaimedThumbnailJob(
                        j.getId(), j.getAssetId(), token, j.getGeneration(), j.getAttempts()))
                .orElse(null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markThumbnailJobSucceeded(Long jobId, String claimToken, int generation) {
        markThumbnailJobSucceeded(jobId, claimToken, generation, Long.MAX_VALUE, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markThumbnailJobSucceeded(Long jobId, String claimToken, int generation,
                                          long deadlineNanos, java.util.function.LongSupplier clock) {
        if (thumbnailJobRepository == null || jobId == null || claimToken == null) {
            return;
        }
        applyDbDeadline(deadlineNanos, clock);
        thumbnailJobRepository.markSucceededIfOwned(jobId, claimToken, generation, java.time.LocalDateTime.now());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordThumbnailJobFailure(Long jobId, String claimToken, int generation, boolean terminal,
                                          String errorMessage, int currentAttempts) {
        recordThumbnailJobFailure(jobId, claimToken, generation, terminal, errorMessage, currentAttempts,
                Long.MAX_VALUE, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordThumbnailJobFailure(Long jobId, String claimToken, int generation, boolean terminal,
                                          String errorMessage, int currentAttempts,
                                          long deadlineNanos, java.util.function.LongSupplier clock) {
        if (thumbnailJobRepository == null || jobId == null || claimToken == null) {
            return;
        }
        applyDbDeadline(deadlineNanos, clock);
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        int retryIndex = Math.max(0, currentAttempts - 1);
        long backoffSeconds = Math.min(
                THUMBNAIL_JOB_MAX_RETRY_SECONDS,
                THUMBNAIL_JOB_BASE_RETRY_SECONDS << Math.min(4, retryIndex));
        String truncated = errorMessage != null && errorMessage.length() > 500
                ? errorMessage.substring(0, 500)
                : errorMessage;
        thumbnailJobRepository.recordFailureIfOwned(
                jobId, claimToken, generation, terminal, truncated, now.plusSeconds(backoffSeconds), now);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void deleteThumbnailJobIfOwned(Long jobId, String claimToken, int generation) {
        deleteThumbnailJobIfOwned(jobId, claimToken, generation, Long.MAX_VALUE, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void deleteThumbnailJobIfOwned(Long jobId, String claimToken, int generation,
                                          long deadlineNanos, java.util.function.LongSupplier clock) {
        if (thumbnailJobRepository == null || jobId == null || claimToken == null) {
            return;
        }
        applyDbDeadline(deadlineNanos, clock);
        thumbnailJobRepository.deleteIfOwned(jobId, claimToken, generation);
    }

    /**
     * FAILED로 소진된 작업을 운영자/수동 복구로 재시도 가능 상태(PENDING)로 되돌린다(generation은 단조 유지).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean replayFailedThumbnailJob(Long assetId) {
        if (thumbnailJobRepository == null || assetId == null) {
            return false;
        }
        return thumbnailJobRepository.resetFailedForReplay(assetId, java.time.LocalDateTime.now()) > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public boolean verifyAsyncThumbnailAttemptStillValid(
            Long assetId, String thumbnailS3Key, AsyncThumbnailSafetyHandle safetyHandle,
            ClaimedThumbnailJob claimedJob, long deadlineNanos, java.util.function.LongSupplier clock) {
        if (claimedJob != null && thumbnailJobRepository != null) {
            applyDbDeadline(deadlineNanos, clock);
            if (!thumbnailJobRepository.existsActiveClaim(
                    claimedJob.jobId(), claimedJob.claimToken(), claimedJob.generation(),
                    java.time.LocalDateTime.now())) {
                return false;
            }
        }
        if (storageCleanupOutboxService != null && safetyHandle != null) {
            applyDbDeadline(deadlineNanos, clock);
            if (!storageCleanupOutboxService.isNeverClaimed(safetyHandle.primaryOutboxId())) {
                return false;
            }
            applyDbDeadline(deadlineNanos, clock);
            if (!storageCleanupOutboxService.isNeverClaimed(safetyHandle.followUpOutboxId())) {
                return false;
            }
        }
        if (noteRepository != null && assetRepository != null) {
            applyDbDeadline(deadlineNanos, clock);
            return assetRepository.existsByIdAndStatusAndPendingThumbnailObjectKey(
                    assetId, AssetStatus.ACTIVE, thumbnailS3Key);
        }
        return true;
    }

    private boolean isAsyncThumbnailAttemptStillValid(
            Long assetId, String thumbnailS3Key, AsyncThumbnailSafetyHandle safetyHandle,
            ClaimedThumbnailJob claimedJob) {
        if (claimedJob != null && thumbnailJobRepository != null) {
            if (!thumbnailJobRepository.existsActiveClaim(
                    claimedJob.jobId(), claimedJob.claimToken(), claimedJob.generation(),
                    java.time.LocalDateTime.now())) {
                return false;
            }
        }
        if (storageCleanupOutboxService != null && safetyHandle != null) {
            if (!storageCleanupOutboxService.isNeverClaimed(safetyHandle.primaryOutboxId())
                    || !storageCleanupOutboxService.isNeverClaimed(safetyHandle.followUpOutboxId())) {
                return false;
            }
        }
        if (noteRepository != null && assetRepository != null) {
            return assetRepository.existsByIdAndStatusAndPendingThumbnailObjectKey(
                    assetId, AssetStatus.ACTIVE, thumbnailS3Key);
        }
        return true;
    }

    private void safeDirectDeleteThumbnail(Long assetId, String thumbnailS3Key) {
        try {
            s3Service.deleteFile(thumbnailS3Key);
            log.warn("[Thumbnail] 고아 썸네일 직접 삭제 - assetId: {}, thumbnailS3Key: {}",
                    assetId, thumbnailS3Key);
        } catch (Exception deleteException) {
            log.error("[Thumbnail] 고아 썸네일 직접 삭제 실패 - assetId: {}, thumbnailS3Key: {}, error: {}",
                    assetId, thumbnailS3Key, deleteException.getMessage());
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Long claimAsyncThumbnailIntentWithSafetyOutbox(Long assetId, String thumbnailS3Key) {
        AsyncThumbnailSafetyHandle handle = claimAsyncThumbnailSafetyHandle(assetId, thumbnailS3Key);
        return handle != null ? handle.primaryOutboxId() : null;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public AsyncThumbnailSafetyHandle claimAsyncThumbnailSafetyHandle(Long assetId, String thumbnailS3Key) {
        return claimAsyncThumbnailSafetyHandle(assetId, thumbnailS3Key, null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public AsyncThumbnailSafetyHandle claimAsyncThumbnailSafetyHandle(
            Long assetId, String thumbnailS3Key, ClaimedThumbnailJob claimedJob) {
        return claimAsyncThumbnailSafetyHandle(assetId, thumbnailS3Key, claimedJob, Long.MAX_VALUE, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public AsyncThumbnailSafetyHandle claimAsyncThumbnailSafetyHandle(
            Long assetId, String thumbnailS3Key, ClaimedThumbnailJob claimedJob, long remainingBudgetMs) {
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                Math.max(1L, remainingBudgetMs));
        return claimAsyncThumbnailSafetyHandle(assetId, thumbnailS3Key, claimedJob, deadlineNanos, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public AsyncThumbnailSafetyHandle claimAsyncThumbnailSafetyHandle(
            Long assetId, String thumbnailS3Key, ClaimedThumbnailJob claimedJob,
            long deadlineNanos, java.util.function.LongSupplier clock) {
        applyDbDeadline(deadlineNanos, clock);
        Asset asset = assetRepository.findById(assetId).orElse(null);
        if (asset == null || asset.getStatus() != AssetStatus.ACTIVE) {
            return null;
        }
        // 일관된 잠금 순서: Note(FOR NO KEY UPDATE) -> Asset 재조회 -> AssetThumbnailJob(FOR UPDATE)
        // 복수 잠금/SQL 누적 대기가 절대 deadline을 넘지 않도록 매 잠금 직전 남은 예산을 재적용한다.
        if (noteRepository != null) {
            applyDbDeadline(deadlineNanos, clock);
            noteRepository.lockByIdForNoKeyUpdate(asset.getNoteId());
            if (entityManager != null) {
                entityManager.clear();
            }
        }
        applyDbDeadline(deadlineNanos, clock);
        Asset locked = assetRepository.findById(assetId).orElse(null);
        if (locked == null || locked.getStatus() != AssetStatus.ACTIVE) {
            return null;
        }
        if (claimedJob != null && thumbnailJobRepository != null) {
            applyDbDeadline(deadlineNanos, clock);
            AssetThumbnailJob job = thumbnailJobRepository.findByIdForUpdate(claimedJob.jobId()).orElse(null);
            // row 잠금 획득 직후의 현재 시각으로 lease 유효성을 판정하여 잠금 대기 중 만료 경합을 차단한다.
            java.time.LocalDateTime postLockNow = java.time.LocalDateTime.now();
            if (job == null
                    || !assetId.equals(job.getAssetId())
                    || !job.isActivelyOwnedBy(claimedJob.claimToken(), claimedJob.generation(), postLockNow)) {
                log.warn("[Thumbnail] 만료/대체된 썸네일 작업 lease로 intent 기록 차단 - assetId: {}, jobId: {}, gen: {}",
                        assetId, claimedJob.jobId(), claimedJob.generation());
                throw new BusinessException(ErrorCode.ASSET4091);
            }
            if (locked.getThumbnailObjectKey() != null && !locked.getThumbnailObjectKey().isBlank()) {
                log.warn("[Thumbnail] 이미 썸네일이 연결된 자산에 구 워커 intent 기록 차단 - assetId: {}, existingThumb: {}",
                        assetId, locked.getThumbnailObjectKey());
                throw new BusinessException(ErrorCode.ASSET4091);
            }
        }
        applyDbDeadline(deadlineNanos, clock);
        locked.claimPendingThumbnail(thumbnailS3Key);
        assetRepository.saveAndFlush(locked);
        if (storageCleanupOutboxService != null) {
            applyDbDeadline(deadlineNanos, clock);
            java.time.LocalDateTime now = java.time.LocalDateTime.now();
            Long primaryId = storageCleanupOutboxService.enqueueInCurrentTx(
                    thumbnailS3Key, null, now.plusMinutes(ASYNC_THUMB_PRIMARY_SAFETY_MINUTES));
            applyDbDeadline(deadlineNanos, clock);
            Long followUpId = storageCleanupOutboxService.enqueueInCurrentTx(
                    thumbnailS3Key, null, now.plusMinutes(ASYNC_THUMB_FOLLOWUP_SAFETY_MINUTES));
            return new AsyncThumbnailSafetyHandle(primaryId, followUpId);
        }
        return new AsyncThumbnailSafetyHandle(-1L, -1L);
    }

    Semaphore renderPermitsForTest() {
        return renderPermits;
    }

    /**
     * PDF 첫 페이지를 격리된 워커 프로세스(-Xmx128m, 타임아웃)에서 썸네일로 변환한다.
     */
    byte[] createPdfThumbnail(byte[] pdfBytes) throws Exception {
        return createPdfThumbnail(pdfBytes, DEFAULT_THUMBNAIL_TIME_BUDGET_MS);
    }

    byte[] createPdfThumbnail(byte[] pdfBytes, long maxBudgetMs) throws Exception {
        long effectiveBudgetMs = maxBudgetMs > 0L
                ? Math.min(maxBudgetMs, DEFAULT_THUMBNAIL_TIME_BUDGET_MS)
                : DEFAULT_THUMBNAIL_TIME_BUDGET_MS;
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(effectiveBudgetMs);
        boolean acquired = renderPermits.tryAcquire(
                Math.max(1L, effectiveBudgetMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        if (!acquired) {
            log.warn("[Thumbnail] 썸네일 렌더 permit 대기 예산 초과 ({}ms) - 재시도 가능 오류로 반환", effectiveBudgetMs);
            throw new BusinessException(ErrorCode.COMMON500);
        }
        try {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                log.warn("[Thumbnail] 썸네일 렌더 permit 획득 직후 시간 예산 소진 ({}ms)", effectiveBudgetMs);
                throw new BusinessException(ErrorCode.COMMON500);
            }
            long remainingRenderMs = Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remainingNanos));
            return PdfIsolationRunner.renderPdfThumbnail(pdfBytes, remainingRenderMs);
        } finally {
            renderPermits.release();
        }
    }

    /**
     * 격리 워커 내부에서 실행되는 PDF 첫 페이지 렌더링 구현.
     */
    public static byte[] createPdfThumbnailDirect(byte[] pdfBytes) throws Exception {
        try (PDDocument document = Loader.loadPDF(
                new RandomAccessReadBuffer(pdfBytes),
                null,
                null,
                null,
                MemoryUsageSetting.setupMainMemoryOnly(MAX_PDF_MEMORY_BYTES).streamCache)) {
            if (document.getNumberOfPages() == 0) {
                throw new IllegalArgumentException("PDF에 페이지가 없습니다.");
            }

            PDPage firstPage = document.getPage(0);
            PDRectangle box = firstPage.getCropBox() != null
                    ? firstPage.getCropBox()
                    : firstPage.getMediaBox();
            if (box == null
                    || !Float.isFinite(box.getWidth())
                    || !Float.isFinite(box.getHeight())
                    || box.getWidth() <= 0f
                    || box.getHeight() <= 0f) {
                throw new IllegalArgumentException("PDF 페이지 크기가 올바르지 않습니다.");
            }

            float widthPt = Math.max(1f, box.getWidth());
            float heightPt = Math.max(1f, box.getHeight());
            float baseScale = PDF_DPI / 72f;
            float edgeScale = Math.min(
                    (float) MAX_PDF_RENDER_EDGE_PX / widthPt,
                    (float) MAX_PDF_RENDER_EDGE_PX / heightPt);
            float areaScale = (float) Math.sqrt((double) MAX_PDF_RENDER_PIXELS / ((double) widthPt * heightPt));
            float scale = Math.min(baseScale, Math.min(edgeScale, areaScale));
            if (!Float.isFinite(scale) || scale <= 0f) {
                throw new IllegalArgumentException("PDF 페이지 스케일이 올바르지 않습니다.");
            }

            AssetContentValidator.validatePdfPageEmbeddedImages(firstPage);

            PDFRenderer pdfRenderer = new PDFRenderer(document);
            pdfRenderer.setSubsamplingAllowed(true);
            BufferedImage image = pdfRenderer.renderImage(0, scale);

            return resizeAndConvertToJpeg(image);
        }
    }

    /**
     * 이미지를 썸네일로 리사이즈 (디코딩 전 ImageReader 헤더 픽셀 상한 preflight 적용)
     */
    byte[] createImageThumbnail(byte[] imageBytes) throws Exception {
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(imageBytes))) {
            if (iis == null) {
                throw new IllegalArgumentException("이미지를 읽을 수 없습니다.");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException("이미지를 읽을 수 없습니다.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1) {
                    throw new IllegalArgumentException("이미지 크기가 올바르지 않습니다.");
                }
                if (width > AssetContentValidator.IMAGE_MAX_DIMENSION_PX
                        || height > AssetContentValidator.IMAGE_MAX_DIMENSION_PX
                        || (long) width * height > AssetContentValidator.IMAGE_MAX_PIXELS) {
                    throw new BusinessException(ErrorCode.ASSET4002);
                }
                BufferedImage image = reader.read(0);
                if (image == null) {
                    throw new IllegalArgumentException("이미지를 읽을 수 없습니다.");
                }
                return resizeAndConvertToJpeg(image);
            } finally {
                reader.dispose();
            }
        }
    }

    /**
     * 이미지 리사이즈 및 JPEG 변환 (투명 배경 처리 포함)
     */
    private static byte[] resizeAndConvertToJpeg(BufferedImage originalImage) throws Exception {
        // 원본 비율 유지하면서 리사이즈
        int originalWidth = originalImage.getWidth();
        int originalHeight = originalImage.getHeight();

        double widthRatio = (double) THUMBNAIL_WIDTH / originalWidth;
        double heightRatio = (double) THUMBNAIL_HEIGHT / originalHeight;
        double ratio = Math.min(widthRatio, heightRatio);

        int newWidth = Math.max(1, (int) Math.round(originalWidth * ratio));
        int newHeight = Math.max(1, (int) Math.round(originalHeight * ratio));

        // 고품질 리사이즈 (TYPE_INT_RGB로 생성)
        BufferedImage resizedImage = new BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = resizedImage.createGraphics();

        // 투명 PNG 처리: 흰색 배경으로 채우기
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, newWidth, newHeight);

        // 렌더링 힌트 설정
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        // 원본 이미지 그리기
        graphics.drawImage(originalImage, 0, 0, newWidth, newHeight, null);
        graphics.dispose();

        // JPEG 품질을 명시적으로 제어해서 썸네일 용량/품질 균형을 맞춘다.
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            throw new IllegalStateException("JPEG writer를 찾을 수 없습니다.");
        }

        ImageWriter writer = writers.next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
            writer.setOutput(ios);
            ImageWriteParam writeParam = writer.getDefaultWriteParam();
            if (writeParam.canWriteCompressed()) {
                writeParam.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                writeParam.setCompressionQuality(THUMBNAIL_QUALITY);
            }
            writer.write(null, new IIOImage(resizedImage, null, null), writeParam);
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }

    /**
     * GCS에서 파일 직접 읽기 - 크기 체크 포함 (private 버킷 지원)
     */
    private byte[] readFileWithSizeCheck(String gcsKey) {
        return s3Service.readFileBytesBounded(gcsKey, MAX_FILE_SIZE_BYTES, ErrorCode.ASSET4002);
    }

    /**
     * 구 버전 바이너리(_thumb.jpg)와 물리적으로 분리되는 DB 선행 영속화 전용 썸네일 접미사.
     * 구 버전은 fileName.split("_")[0] + "_thumb.jpg"만 생성하므로 "_t2_thumb.jpg"와 절대 충돌하지 않는다.
     */
    public static final String TRACKED_THUMBNAIL_SUFFIX = "_t2_thumb.jpg";

    /**
     * 썸네일 S3 키 생성 (레거시 비추적 형식)
     * users/{userId}/notes/{noteId}/assets/{uuid}_{filename}
     * → users/{userId}/notes/{noteId}/thumbnails/{uuid}_thumb.jpg
     */
    public static String generateThumbnailS3Key(String originalS3Key) {
        return generateThumbnailS3Key(originalS3Key, null);
    }

    public static String generateThumbnailS3Key(String originalS3Key, String attemptSuffix) {
        return buildThumbnailS3Key(originalS3Key, attemptSuffix, "_thumb.jpg");
    }

    /**
     * DB 안전망 선행 영속화(outbox + pending_thumbnail_object_key)를 거치는 신규 시도 전용 썸네일 키를 생성한다.
     * 배경 고아 대조 스캔은 이 접미사(_t2_thumb.jpg)와 /confirmed/ 범위만 대상으로 삼아 구 바이너리와의 혼재 배포에서 fail-closed로 동작한다.
     */
    public static String generateTrackedThumbnailS3Key(String originalS3Key, String attemptSuffix) {
        return buildThumbnailS3Key(originalS3Key, attemptSuffix, TRACKED_THUMBNAIL_SUFFIX);
    }

    private static final java.util.regex.Pattern CANONICAL_ASSET_OR_CONFIRMED_KEY_PATTERN =
            java.util.regex.Pattern.compile("^(users/[0-9]+/notes/[0-9]+)/(?:assets|confirmed)/(.+)\\z",
                    java.util.regex.Pattern.DOTALL);

    private static String buildThumbnailS3Key(String originalS3Key, String attemptSuffix, String suffix) {
        java.util.regex.Matcher canonical = CANONICAL_ASSET_OR_CONFIRMED_KEY_PATTERN.matcher(originalS3Key);
        if (canonical.matches()) {
            String notePrefix = canonical.group(1);
            String safeLeaf = sanitizeLeafSegment(canonical.group(2));
            String uuid = safeLeaf.split("_")[0];
            String leaf = (attemptSuffix != null && !attemptSuffix.isBlank())
                    ? uuid + "-" + attemptSuffix + suffix
                    : uuid + suffix;
            return notePrefix + "/thumbnails/" + leaf;
        }

        String[] parts = originalS3Key.split("/");
        if (parts.length < 5) {
            throw new IllegalArgumentException("잘못된 S3 키 형식: " + originalS3Key);
        }

        // UUID 추출 (파일명에서 첫 번째 '_' 앞부분)
        String fileName = sanitizeLeafSegment(parts[parts.length - 1]);
        String uuid = fileName.split("_")[0];
        String leaf = (attemptSuffix != null && !attemptSuffix.isBlank())
                ? uuid + "-" + attemptSuffix + suffix
                : uuid + suffix;

        // users/{userId}/notes/{noteId}/thumbnails/{uuid}[-attempt]{suffix}
        return String.format("%s/%s/%s/%s/thumbnails/%s",
                parts[0], parts[1], parts[2], parts[3], leaf);
    }

    private static String sanitizeLeafSegment(String raw) {
        if (raw == null || raw.isBlank()) {
            return "file";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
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

    /**
     * Asset 엔티티의 thumbnailS3Key 업데이트 (별도 트랜잭션)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateAssetThumbnail(Long assetId, String thumbnailS3Key) {
        updateAssetThumbnail(assetId, thumbnailS3Key, null, null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateAssetThumbnail(Long assetId, String thumbnailS3Key, Long safetyOutboxId) {
        updateAssetThumbnail(assetId, thumbnailS3Key, safetyOutboxId, null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateAssetThumbnail(Long assetId, String thumbnailS3Key, Long safetyOutboxId, Long followUpOutboxId) {
        updateAssetThumbnail(assetId, thumbnailS3Key, safetyOutboxId, followUpOutboxId, null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateAssetThumbnail(Long assetId, String thumbnailS3Key, Long safetyOutboxId,
                                     Long followUpOutboxId, ClaimedThumbnailJob claimedJob) {
        updateAssetThumbnail(assetId, thumbnailS3Key, safetyOutboxId, followUpOutboxId,
                claimedJob, Long.MAX_VALUE, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateAssetThumbnail(Long assetId, String thumbnailS3Key, Long safetyOutboxId,
                                     Long followUpOutboxId, ClaimedThumbnailJob claimedJob, long remainingBudgetMs) {
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                Math.max(1L, remainingBudgetMs));
        updateAssetThumbnail(assetId, thumbnailS3Key, safetyOutboxId, followUpOutboxId,
                claimedJob, deadlineNanos, System::nanoTime);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateAssetThumbnail(Long assetId, String thumbnailS3Key, Long safetyOutboxId,
                                     Long followUpOutboxId, ClaimedThumbnailJob claimedJob,
                                     long deadlineNanos, java.util.function.LongSupplier clock) {
        applyDbDeadline(deadlineNanos, clock);
        Asset asset = assetRepository.findById(assetId)
                .orElseThrow(() -> {
                    log.warn("[Thumbnail] Asset 미존재로 썸네일 연결 실패 - assetId: {}, thumbnailS3Key: {}",
                            assetId, thumbnailS3Key);
                    return new BusinessException(ErrorCode.ASSET4041);
                });

        // 일관된 잠금 순서: Note(FOR NO KEY UPDATE) -> Asset 재조회 -> AssetThumbnailJob(FOR UPDATE)
        // 복수 잠금/SQL 누적 대기가 절대 deadline을 넘지 않도록 매 잠금 직전 남은 예산을 재적용한다.
        if (noteRepository != null) {
            applyDbDeadline(deadlineNanos, clock);
            noteRepository.lockByIdForNoKeyUpdate(asset.getNoteId());
            if (entityManager != null) {
                entityManager.clear();
            }
        }
        applyDbDeadline(deadlineNanos, clock);
        Asset locked = assetRepository.findById(assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ASSET4041));
        if (locked.getStatus() != AssetStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.ASSET4041);
        }
        AssetThumbnailJob lockedJob = null;
        if (claimedJob != null && thumbnailJobRepository != null) {
            applyDbDeadline(deadlineNanos, clock);
            lockedJob = thumbnailJobRepository.findByIdForUpdate(claimedJob.jobId()).orElse(null);
            // row 잠금 획득 직후의 현재 시각으로 lease 유효성을 판정하여 잠금 대기 중 만료 경합을 차단한다.
            java.time.LocalDateTime postLockNow = java.time.LocalDateTime.now();
            if (lockedJob == null
                    || !assetId.equals(lockedJob.getAssetId())
                    || !lockedJob.isActivelyOwnedBy(claimedJob.claimToken(), claimedJob.generation(), postLockNow)) {
                log.warn("[Thumbnail] 만료/대체된 썸네일 작업 lease로 최종 연결 차단 - assetId: {}, jobId: {}, gen: {}",
                        assetId, claimedJob.jobId(), claimedJob.generation());
                throw new BusinessException(ErrorCode.ASSET4091);
            }
            if (locked.getThumbnailObjectKey() != null && !locked.getThumbnailObjectKey().isBlank()) {
                log.warn("[Thumbnail] 이미 썸네일이 연결된 자산에 구 워커 덮어쓰기 차단 - assetId: {}, existingThumb: {}",
                        assetId, locked.getThumbnailObjectKey());
                throw new BusinessException(ErrorCode.ASSET4091);
            }
        }
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        // 동시 재시도 소유권 검사: 추적 중인 비동기 시도는 pendingThumbnailObjectKey가 자기 시도 키와 일치해야만 연결한다.
        boolean trackedAttempt = (safetyOutboxId != null && safetyOutboxId > 0)
                || (followUpOutboxId != null && followUpOutboxId > 0);
        if (trackedAttempt) {
            if (!thumbnailS3Key.equals(locked.getPendingThumbnailObjectKey())) {
                log.warn("[Thumbnail] 후발 시도에 의해 소유권이 대체되어 썸네일 연결 중단 - assetId: {}, attemptKey: {}, currentPending: {}",
                        assetId, thumbnailS3Key, locked.getPendingThumbnailObjectKey());
                throw new BusinessException(ErrorCode.ASSET4091);
            }
        } else if (locked.getPendingThumbnailObjectKey() != null
                && !thumbnailS3Key.equals(locked.getPendingThumbnailObjectKey())) {
            log.warn("[Thumbnail] 다른 pending 썸네일 시도가 진행 중이어서 연결 중단 - assetId: {}, attemptKey: {}, currentPending: {}",
                    assetId, thumbnailS3Key, locked.getPendingThumbnailObjectKey());
            throw new BusinessException(ErrorCode.ASSET4091);
        }
        if (storageCleanupOutboxService != null) {
            if (safetyOutboxId != null && safetyOutboxId > 0) {
                applyDbDeadline(deadlineNanos, clock);
                if (!storageCleanupOutboxService.deleteOutboxIfNeverClaimedInCurrentTx(safetyOutboxId)) {
                    log.warn("[Thumbnail] 안전망 outbox가 이미 정리 선점 이력이 있어 썸네일 연결을 영구 중단 - assetId: {}, outboxId: {}",
                            assetId, safetyOutboxId);
                    throw new BusinessException(ErrorCode.ASSET4091);
                }
            }
            if (followUpOutboxId != null && followUpOutboxId > 0) {
                applyDbDeadline(deadlineNanos, clock);
                if (!storageCleanupOutboxService.deleteOutboxIfNeverClaimedInCurrentTx(followUpOutboxId)) {
                    log.warn("[Thumbnail] 후속 안전망 outbox가 이미 정리 선점 이력이 있어 썸네일 연결을 영구 중단 - assetId: {}, outboxId: {}",
                            assetId, followUpOutboxId);
                    throw new BusinessException(ErrorCode.ASSET4091);
                }
            }
        }
        applyDbDeadline(deadlineNanos, clock);
        String previousThumbnailKey = locked.getThumbnailObjectKey();
        if (storageCleanupOutboxService != null
                && previousThumbnailKey != null
                && !previousThumbnailKey.equals(thumbnailS3Key)
                && !previousThumbnailKey.equals(locked.getObjectKey())) {
            // 기존에 연결되어 있던 별도 썸네일 키를 교체할 경우 같은 트랜잭션에서 outbox에 수거 등록한다.
            var cleanup = java.util.List.of(
                    new StorageCleanupOutboxService.CleanupTarget(previousThumbnailKey, null, now));
            if (DbDeadlineSupport.isBounded(deadlineNanos)) {
                storageCleanupOutboxService.enqueueInCurrentTxUntil(cleanup, deadlineNanos, clock);
                applyDbDeadline(deadlineNanos, clock);
            } else {
                storageCleanupOutboxService.enqueueAndScheduleAfterCommit(cleanup);
            }
        }
        locked.updateThumbnail(thumbnailS3Key);
        if (thumbnailS3Key.equals(locked.getPendingThumbnailObjectKey())) {
            locked.clearPendingThumbnailObjectKey();
        }
        assetRepository.saveAndFlush(locked);
        if (lockedJob != null) {
            applyDbDeadline(deadlineNanos, clock);
            // 동일 트랜잭션 안에서 자산 연결과 작업 SUCCEEDED 전이를 원자 확정한다.
            lockedJob.markSucceeded(now);
            thumbnailJobRepository.saveAndFlush(lockedJob);
        }
        log.info("[Thumbnail] Asset 업데이트 완료 - assetId: {}, thumbnailS3Key: {}",
                assetId, thumbnailS3Key);
    }
}
