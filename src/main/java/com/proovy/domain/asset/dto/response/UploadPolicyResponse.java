package com.proovy.domain.asset.dto.response;

import com.proovy.domain.asset.constant.AllowedMimeType;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.service.AssetContentValidator;
import com.proovy.domain.asset.service.AssetsServiceImpl;
import com.proovy.domain.run.contract.BrowserRunContract;
import com.proovy.domain.run.snapshot.RunSnapshotProperties;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.util.Arrays;
import java.util.List;

/**
 * GET /api/assets/upload-policy 공개 업로드 정책 응답.
 * 모든 수치는 서버 실제 검증 상수 및 {@link RunSnapshotProperties.TurnAttachmentPolicy}와 동일한 단일 소스에서 파생한다.
 */
@Getter
@Builder
@Schema(description = "자산 업로드 정책 응답")
public class UploadPolicyResponse {

    private static final long BYTES_PER_MB = 1024L * 1024L;

    public static final int DEFAULT_TURN_MAX_COUNT = 3;
    public static final long DEFAULT_TURN_MAX_TOTAL_BYTES = 30L * BYTES_PER_MB;
    public static final int DEFAULT_TURN_MAX_PDF_PAGES = 50;

    @Schema(description = "허용 MIME 타입 목록", example = "[\"application/pdf\", \"image/png\", \"image/jpeg\", \"image/webp\"]")
    private List<String> allowedMimeTypes;

    @Schema(description = "허용 업로드 용도 목록", example = "[\"NOTE_ASSET\", \"TURN_ATTACHMENT\"]")
    private List<String> allowedPurposes;

    @Schema(description = "PDF 업로드 제한")
    private PdfPolicy pdf;

    @Schema(description = "이미지 업로드 제한")
    private ImagePolicy image;

    @Schema(description = "턴 첨부 제한")
    private TurnAttachmentPolicy turnAttachment;

    @Schema(description = "노트당 보관함(NOTE_ASSET) 총 저장 한도 (bytes)", example = "536870912")
    private long noteStorageLimitBytes;

    @Getter
    @Builder
    public static class PdfPolicy {
        private long maxFileSizeBytes;
        private int maxFileSizeMb;
        private int maxPages;
    }

    @Getter
    @Builder
    public static class ImagePolicy {
        private long maxFileSizeBytes;
        private int maxFileSizeMb;
        private int maxDimensionPx;
        private long maxPixels;
    }

    @Getter
    @Builder
    public static class TurnAttachmentPolicy {
        private int maxAttachmentsPerTurn;
        private long maxTotalSizeBytes;
        private int maxPdfPages;
        private long maxPdfSizeBytes;
        private long maxImageSizeBytes;
    }

    public static UploadPolicyResponse current() {
        return build(
                DEFAULT_TURN_MAX_COUNT,
                DEFAULT_TURN_MAX_TOTAL_BYTES,
                DEFAULT_TURN_MAX_PDF_PAGES,
                AssetContentValidator.PDF_MAX_BYTES,
                AssetContentValidator.IMAGE_MAX_BYTES);
    }

    public static UploadPolicyResponse from(RunSnapshotProperties properties) {
        if (properties == null || properties.turnAttachments() == null) {
            return current();
        }
        RunSnapshotProperties.TurnAttachmentPolicy ta = properties.turnAttachments();
        int clampedCount = Math.max(1, Math.min(ta.maxCount(), BrowserRunContract.TURN_ATTACHMENT_IDS_WIRE_MAX));
        long clampedTotalBytes = Math.max(1L, ta.maxTotalSize().toBytes());
        int clampedPdfPages = Math.max(1, Math.min(ta.maxPdfPages(), AssetContentValidator.PDF_MAX_PAGES));
        long clampedPdfBytes = Math.max(1L, Math.min(ta.maxPdfSize().toBytes(), AssetContentValidator.PDF_MAX_BYTES));
        long clampedImageBytes = Math.max(1L, Math.min(ta.maxImageSize().toBytes(), AssetContentValidator.IMAGE_MAX_BYTES));
        return build(clampedCount, clampedTotalBytes, clampedPdfPages, clampedPdfBytes, clampedImageBytes);
    }

    private static UploadPolicyResponse build(
            int maxAttachmentsPerTurn,
            long maxTurnTotalBytes,
            int maxTurnPdfPages,
            long maxTurnPdfBytes,
            long maxTurnImageBytes) {
        return UploadPolicyResponse.builder()
                .allowedMimeTypes(Arrays.stream(AllowedMimeType.values())
                        .map(AllowedMimeType::getMimeType)
                        .toList())
                .allowedPurposes(Arrays.stream(AssetPurpose.values())
                        .map(Enum::name)
                        .toList())
                .pdf(PdfPolicy.builder()
                        .maxFileSizeBytes(AssetContentValidator.PDF_MAX_BYTES)
                        .maxFileSizeMb((int) (AssetContentValidator.PDF_MAX_BYTES / BYTES_PER_MB))
                        .maxPages(AssetContentValidator.PDF_MAX_PAGES)
                        .build())
                .image(ImagePolicy.builder()
                        .maxFileSizeBytes(AssetContentValidator.IMAGE_MAX_BYTES)
                        .maxFileSizeMb((int) (AssetContentValidator.IMAGE_MAX_BYTES / BYTES_PER_MB))
                        .maxDimensionPx(AssetContentValidator.IMAGE_MAX_DIMENSION_PX)
                        .maxPixels(AssetContentValidator.IMAGE_MAX_PIXELS)
                        .build())
                .turnAttachment(TurnAttachmentPolicy.builder()
                        .maxAttachmentsPerTurn(maxAttachmentsPerTurn)
                        .maxTotalSizeBytes(maxTurnTotalBytes)
                        .maxPdfPages(maxTurnPdfPages)
                        .maxPdfSizeBytes(maxTurnPdfBytes)
                        .maxImageSizeBytes(maxTurnImageBytes)
                        .build())
                .noteStorageLimitBytes(AssetsServiceImpl.NOTE_STORAGE_LIMIT)
                .build();
    }
}
