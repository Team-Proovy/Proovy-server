package com.proovy.domain.asset.index;

import java.time.Instant;
import java.util.UUID;

/**
 * {@code asset_index_jobs} 테이블 행의 불변 스냅샷.
 */
public record AssetIndexJob(
        UUID jobId,
        long noteId,
        long assetId,
        long userId,
        String sha256,
        String extractionVersion,
        int totalPages,
        AssetIndexJobStatus status,
        int nextPage,
        int processedPages,
        int indexedPages,
        int succeededPages,
        int limitedPages,
        int failedPages,
        int attempt,
        int batchRetryCount,
        int maxBatchRetries,
        String fenceToken,
        String leaseOwner,
        Instant leaseExpiresAt,
        String lastErrorCode,
        Instant createdAt,
        Instant updatedAt) {

    public AssetIndexStatusView toStatusView() {
        return new AssetIndexStatusView(status.toPublicStatus(), indexedPages, totalPages);
    }
}
