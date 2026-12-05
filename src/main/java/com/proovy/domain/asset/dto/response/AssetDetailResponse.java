package com.proovy.domain.asset.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.index.AssetIndexStatusView;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

@Getter
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "자산 상세 정보 + OCR 결과 응답")
public class AssetDetailResponse {

    @Schema(description = "자산 ID", example = "1")
    private Long assetId;

    @Schema(description = "소속 노트 ID", example = "10")
    private Long noteId;

    @Schema(description = "업로드 용도 (NOTE_ASSET, TURN_ATTACHMENT)", example = "NOTE_ASSET")
    private String purpose;

    @Schema(description = "턴 첨부 불투명 UUID 식별자 (purpose가 TURN_ATTACHMENT이고 ACTIVE일 때만 포함)",
            example = "550e8400-e29b-41d4-a716-446655440000")
    private String attachmentId;

    @Schema(description = "파일 출처 (upload: 업로드)", example = "upload")
    private String source;

    @Schema(description = "파일명", example = "discrete_math_HW2.pdf")
    private String fileName;

    @Schema(description = "파일 크기 (bytes)", example = "1048576")
    private Long fileSize;

    @Schema(description = "MIME 타입", example = "application/pdf")
    private String mimeType;

    @Schema(description = "썸네일 URL (이미지는 즉시 생성, PDF는 비동기 처리)")
    private String thumbnailUrl;

    @Schema(description = "총 페이지 수 (PDF/PPT인 경우)", example = "12")
    private Integer totalPages;

    @Schema(description = "색인 상태 (NOTE_ASSET PDF 전용: NOT_INDEXED, INDEXING, READY, READY_WITH_LIMITATIONS, FAILED)", example = "INDEXING")
    private String indexStatus;

    @Schema(description = "색인 완료된 유효 페이지 수 (NOTE_ASSET PDF 전용)", example = "20")
    private Integer indexedPages;

    @Schema(description = "OCR 처리 상태 (구형 호환 필드, indexStatus로 대체)", example = "completed")
    private String ocrStatus;

    @Schema(description = "OCR 추출 텍스트 (ocrStatus가 completed일 때만 포함)")
    private OcrTextDto ocrText;

    @Schema(description = "OCR 처리 완료 시각", example = "2025-01-05T10:01:00")
    private LocalDateTime ocrProcessedAt;

    @Schema(description = "생성 시각", example = "2025-01-05T10:00:00")
    private LocalDateTime createdAt;

    @Getter
    @Builder
    @Schema(description = "OCR 텍스트 정보")
    public static class OcrTextDto {
        @Schema(description = "페이지별 텍스트 배열")
        private java.util.List<PageText> pages;

        @Schema(description = "전체 텍스트")
        private String fullText;

        @Schema(description = "사용된 OCR 모델명", example = "PaddleOCR-VL")
        private String model;
    }

    @Getter
    @Builder
    @Schema(description = "페이지별 텍스트")
    public static class PageText {
        @Schema(description = "페이지 번호", example = "1")
        private Integer page;

        @Schema(description = "해당 페이지 텍스트")
        private String text;
    }

    private static final ObjectMapper objectMapper = new ObjectMapper();

    public static AssetDetailResponse from(Asset asset) {
        return from(asset, null);
    }

    public static AssetDetailResponse from(Asset asset, String thumbnailUrl) {
        return from(asset, thumbnailUrl, null);
    }

    public static AssetDetailResponse from(Asset asset, String thumbnailUrl, String attachmentId) {
        return from(asset, thumbnailUrl, attachmentId, AssetIndexStatusView.resolveForAsset(asset, null));
    }

    public static AssetDetailResponse from(
            Asset asset, String thumbnailUrl, String attachmentId, AssetIndexStatusView indexStatusView) {
        AssetIndexStatusView effectiveIndex = AssetIndexStatusView.resolveForAsset(asset, indexStatusView);
        Integer effectiveTotalPages = (effectiveIndex != null && effectiveIndex.totalPages() != null)
                ? effectiveIndex.totalPages()
                : asset.getPageCount();
        AssetDetailResponseBuilder builder = AssetDetailResponse.builder()
                .assetId(asset.getId())
                .noteId(asset.getNoteId())
                .purpose((asset.getPurpose() != null ? asset.getPurpose() : AssetPurpose.NOTE_ASSET).name())
                .attachmentId(attachmentId)
                .source(asset.getSource().name())
                .fileName(asset.getFileName())
                .fileSize(asset.getFileSize())
                .mimeType(asset.getMimeType())
                .thumbnailUrl(thumbnailUrl)
                .totalPages(effectiveTotalPages)
                .indexStatus(effectiveIndex != null ? effectiveIndex.statusWireValue() : null)
                .indexedPages(effectiveIndex != null ? effectiveIndex.indexedPages() : null)
                .ocrStatus(asset.getOcrStatus() != null ? asset.getOcrStatus().name() : null)
                .ocrProcessedAt(asset.getOcrProcessedAt())
                .createdAt(asset.getCreatedAt());

        // OCR 완료 시에만 ocrText 파싱
        if (asset.getOcrStatus() == Asset.OcrStatus.completed && asset.getOcrText() != null) {
            try {
                OcrTextDto ocrTextDto = objectMapper.readValue(asset.getOcrText(), OcrTextDto.class);
                builder.ocrText(ocrTextDto);
            } catch (JsonProcessingException e) {
                // 파싱 실패 시 무시
            }
        }

        return builder.build();
    }
}
