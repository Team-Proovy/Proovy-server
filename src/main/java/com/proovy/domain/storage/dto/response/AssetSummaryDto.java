package com.proovy.domain.storage.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.FileCategory;
import com.proovy.domain.asset.index.AssetIndexStatusView;
import lombok.Builder;

import java.time.LocalDateTime;

@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AssetSummaryDto(
        Long assetId,
        String fileName,
        Long fileSize,
        String mimeType,
        String fileCategory,
        String source,
        String indexStatus,
        Integer indexedPages,
        Integer totalPages,
        String ocrStatus,
        String thumbnailUrl,
        LocalDateTime createdAt
) {
    public static AssetSummaryDto of(Asset asset, String thumbnailUrl) {
        return of(asset, thumbnailUrl, null);
    }

    public static AssetSummaryDto of(Asset asset, String thumbnailUrl, AssetIndexStatusView indexStatusView) {
        FileCategory category = FileCategory.fromMimeType(asset.getMimeType());
        String source = asset.getSource() != null
                ? asset.getSource().name().toLowerCase()
                : "upload";

        String ocrStatus = asset.getOcrStatus() != null
                ? asset.getOcrStatus().name().toLowerCase()
                : "pending";

        AssetIndexStatusView effectiveIndex = AssetIndexStatusView.resolveForAsset(asset, indexStatusView);
        Integer effectiveTotalPages = (effectiveIndex != null && effectiveIndex.totalPages() != null)
                ? effectiveIndex.totalPages()
                : asset.getPageCount();

        return AssetSummaryDto.builder()
                .assetId(asset.getId())
                .fileName(asset.getFileName())
                .fileSize(asset.getFileSize())
                .mimeType(asset.getMimeType())
                .fileCategory(category.getValue())
                .source(source)
                .indexStatus(effectiveIndex != null ? effectiveIndex.statusWireValue() : null)
                .indexedPages(effectiveIndex != null ? effectiveIndex.indexedPages() : null)
                .totalPages(effectiveTotalPages)
                .ocrStatus(ocrStatus)
                .thumbnailUrl(thumbnailUrl)
                .createdAt(asset.getCreatedAt())
                .build();
    }
}
