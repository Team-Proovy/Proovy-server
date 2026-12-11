package com.proovy.global.infra.thumbnail;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.service.AssetContentValidator;
import com.proovy.domain.asset.service.PdfIsolationRunner;
import com.proovy.domain.asset.service.StorageCleanupOutboxService;
import com.proovy.domain.note.repository.NoteRepository;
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
    private final ApplicationContext applicationContext;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    @Autowired
    public ThumbnailService(GcsService s3Service,
                            AssetRepository assetRepository,
                            NoteRepository noteRepository,
                            StorageCleanupOutboxService storageCleanupOutboxService,
                            ApplicationContext applicationContext) {
        this.s3Service = s3Service;
        this.assetRepository = assetRepository;
        this.noteRepository = noteRepository;
        this.storageCleanupOutboxService = storageCleanupOutboxService;
        this.applicationContext = applicationContext;
    }

    public ThumbnailService(GcsService s3Service,
                            AssetRepository assetRepository,
                            ApplicationContext applicationContext) {
        this(s3Service, assetRepository, null, null, applicationContext);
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

    public record AsyncThumbnailSafetyHandle(Long primaryOutboxId, Long followUpOutboxId) {
    }

    /**
     * 썸네일 생성 (비동기) - PDF 전용
     * - PDF: 첫 페이지를 이미지로 변환 후 리사이즈
     */
    @Async
    public void generateThumbnailAsync(Long assetId, String s3Key, String mimeType) {
        String thumbnailS3Key = null;
        AsyncThumbnailSafetyHandle safetyHandle = null;
        boolean uploadEntered = false;
        boolean uploadUncertain = false;
        boolean linkPhaseEntered = false;
        try {
            log.info("[Thumbnail] 썸네일 생성 시작 - assetId: {}, s3Key: {}, mimeType: {}",
                    assetId, s3Key, mimeType);

            // 1. 원본 파일 직접 읽기 (private 버킷 지원)
            byte[] fileBytes = readFileWithSizeCheck(s3Key);

            // 2. 썸네일 생성
            byte[] thumbnailBytes;
            if (mimeType.equals("application/pdf")) {
                thumbnailBytes = createPdfThumbnail(fileBytes);
            } else if (mimeType.startsWith("image/")) {
                thumbnailBytes = createImageThumbnail(fileBytes);
            } else {
                log.warn("[Thumbnail] 지원하지 않는 파일 형식 - assetId: {}, mimeType: {}",
                        assetId, mimeType);
                return;
            }

            // 4. 시도별 고유 tracked 썸네일 S3 키 생성 및 Note 잠금 하에 2단계 안전망 outbox 등록
            //    (primary: 정리/연결 배제 게이트, followUp: primary 조기 sweep 후 지연 쓰기·크래시 수거 보장)
            String attemptSuffix = java.util.UUID.randomUUID().toString().substring(0, 8);
            thumbnailS3Key = generateTrackedThumbnailS3Key(s3Key, attemptSuffix);
            safetyHandle = getSelf().claimAsyncThumbnailSafetyHandle(assetId, thumbnailS3Key);
            if (safetyHandle == null && noteRepository != null) {
                log.info("[Thumbnail] 자산이 이미 삭제/비활성 상태라 썸네일 업로드를 중단 - assetId: {}", assetId);
                return;
            }

            // 4.5. 외부 GCS 쓰기 직전 펜스: 이미 정리 선점됐거나 다른 시도가 소유권을 대체했으면 업로드를 차단한다.
            if (!isAsyncThumbnailAttemptStillValid(assetId, thumbnailS3Key, safetyHandle)) {
                log.info("[Thumbnail] 썸네일 업로드 직전 펜스 불일치로 중단 - assetId: {}, thumbnailS3Key: {}",
                        assetId, thumbnailS3Key);
                return;
            }

            // 5. 썸네일 S3 업로드
            uploadEntered = true;
            try (InputStream thumbnailStream = new ByteArrayInputStream(thumbnailBytes)) {
                s3Service.uploadFile(thumbnailS3Key, thumbnailStream,
                        thumbnailBytes.length, "image/jpeg");
            } catch (Exception uploadEx) {
                uploadUncertain = true;
                throw uploadEx;
            }

            // 6. Asset 엔티티 업데이트 및 안전망 outbox 제거 (같은 트랜잭션, 한 번이라도 선점된 outbox는 연결 거부)
            linkPhaseEntered = true;
            getSelf().updateAssetThumbnail(
                    assetId,
                    thumbnailS3Key,
                    safetyHandle != null ? safetyHandle.primaryOutboxId() : null,
                    safetyHandle != null ? safetyHandle.followUpOutboxId() : null);

            log.info("[Thumbnail] 썸네일 생성 완료 - assetId: {}, thumbnailS3Key: {}",
                    assetId, thumbnailS3Key);

        } catch (Exception e) {
            if (thumbnailS3Key != null) {
                if (linkPhaseEntered) {
                    // 커밋 응답 유실(TransactionSystemException 등)로 DB에는 이미 ACTIVE 썸네일 연결이
                    // 커밋됐을 수 있으므로 절대 직접 GCS 삭제하지 않고 outbox 워커(ACTIVE 확인 게이트)에 위임한다.
                    if (storageCleanupOutboxService != null) {
                        storageCleanupOutboxService.enqueueRequiresNew(
                                thumbnailS3Key, null, java.time.LocalDateTime.now());
                    } else if (assetRepository != null
                            && !assetRepository.existsByStatusAndThumbnailObjectKey(AssetStatus.ACTIVE, thumbnailS3Key)) {
                        safeDirectDeleteThumbnail(assetId, thumbnailS3Key);
                    }
                } else if (uploadUncertain || uploadEntered) {
                    // 업로드 실패/불명확 시 기존 지연 안전망(primary/followUp)은 단축·삭제하지 않고 보존한 채
                    // 즉시 수거용 outbox 행만 별도 등록한다.
                    if (storageCleanupOutboxService != null) {
                        storageCleanupOutboxService.enqueueRequiresNew(
                                thumbnailS3Key, null, java.time.LocalDateTime.now());
                    } else {
                        safeDirectDeleteThumbnail(assetId, thumbnailS3Key);
                    }
                }
            }
            log.error("[Thumbnail] 썸네일 생성 실패 - assetId: {}, error: {}",
                    assetId, e.getMessage(), e);
        }
    }

    private boolean isAsyncThumbnailAttemptStillValid(
            Long assetId, String thumbnailS3Key, AsyncThumbnailSafetyHandle safetyHandle) {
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
        Asset asset = assetRepository.findById(assetId).orElse(null);
        if (asset == null || asset.getStatus() != AssetStatus.ACTIVE) {
            return null;
        }
        if (noteRepository != null) {
            noteRepository.lockByIdForNoKeyUpdate(asset.getNoteId());
            if (entityManager != null) {
                entityManager.clear();
            }
        }
        Asset locked = assetRepository.findById(assetId).orElse(null);
        if (locked == null || locked.getStatus() != AssetStatus.ACTIVE) {
            return null;
        }
        locked.claimPendingThumbnail(thumbnailS3Key);
        assetRepository.saveAndFlush(locked);
        if (storageCleanupOutboxService != null) {
            java.time.LocalDateTime now = java.time.LocalDateTime.now();
            Long primaryId = storageCleanupOutboxService.enqueueInCurrentTx(
                    thumbnailS3Key, null, now.plusMinutes(ASYNC_THUMB_PRIMARY_SAFETY_MINUTES));
            Long followUpId = storageCleanupOutboxService.enqueueInCurrentTx(
                    thumbnailS3Key, null, now.plusMinutes(ASYNC_THUMB_FOLLOWUP_SAFETY_MINUTES));
            return new AsyncThumbnailSafetyHandle(primaryId, followUpId);
        }
        return new AsyncThumbnailSafetyHandle(-1L, -1L);
    }

    /**
     * PDF 첫 페이지를 격리된 워커 프로세스(-Xmx128m, 타임아웃)에서 썸네일로 변환한다.
     */
    byte[] createPdfThumbnail(byte[] pdfBytes) throws Exception {
        renderPermits.acquire();
        try {
            return PdfIsolationRunner.renderPdfThumbnail(pdfBytes);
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
        Asset asset = assetRepository.findById(assetId)
                .orElseThrow(() -> {
                    log.warn("[Thumbnail] Asset 미존재로 썸네일 연결 실패 - assetId: {}, thumbnailS3Key: {}",
                            assetId, thumbnailS3Key);
                    return new BusinessException(ErrorCode.ASSET4041);
                });

        if (noteRepository != null) {
            noteRepository.lockByIdForNoKeyUpdate(asset.getNoteId());
            if (entityManager != null) {
                entityManager.clear();
            }
        }
        Asset locked = assetRepository.findById(assetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ASSET4041));
        if (locked.getStatus() != AssetStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.ASSET4041);
        }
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
            if (safetyOutboxId != null && safetyOutboxId > 0
                    && !storageCleanupOutboxService.deleteOutboxIfNeverClaimedInCurrentTx(safetyOutboxId)) {
                log.warn("[Thumbnail] 안전망 outbox가 이미 정리 선점 이력이 있어 썸네일 연결을 영구 중단 - assetId: {}, outboxId: {}",
                        assetId, safetyOutboxId);
                throw new BusinessException(ErrorCode.ASSET4091);
            }
            if (followUpOutboxId != null && followUpOutboxId > 0
                    && !storageCleanupOutboxService.deleteOutboxIfNeverClaimedInCurrentTx(followUpOutboxId)) {
                log.warn("[Thumbnail] 후속 안전망 outbox가 이미 정리 선점 이력이 있어 썸네일 연결을 영구 중단 - assetId: {}, outboxId: {}",
                        assetId, followUpOutboxId);
                throw new BusinessException(ErrorCode.ASSET4091);
            }
        }
        String previousThumbnailKey = locked.getThumbnailObjectKey();
        if (storageCleanupOutboxService != null
                && previousThumbnailKey != null
                && !previousThumbnailKey.equals(thumbnailS3Key)
                && !previousThumbnailKey.equals(locked.getObjectKey())) {
            // 기존에 연결되어 있던 별도 썸네일 키를 교체할 경우 같은 트랜잭션에서 outbox에 수거 등록한다.
            storageCleanupOutboxService.enqueueAndScheduleAfterCommit(
                    java.util.List.of(new StorageCleanupOutboxService.CleanupTarget(
                            previousThumbnailKey, null, java.time.LocalDateTime.now())));
        }
        locked.updateThumbnail(thumbnailS3Key);
        if (thumbnailS3Key.equals(locked.getPendingThumbnailObjectKey())) {
            locked.clearPendingThumbnailObjectKey();
        }
        assetRepository.saveAndFlush(locked);
        log.info("[Thumbnail] Asset 업데이트 완료 - assetId: {}, thumbnailS3Key: {}",
                assetId, thumbnailS3Key);
    }
}
