package com.proovy.global.infra.brain;

/**
 * Brain {@code internal-index-v1} HTTP 클라이언트 경계 ({@code contract-24.md}).
 */
public interface BrainIndexClient {

    /** {@code POST /internal/v1/index/batches} 동기 페이지 조각 색인 호출. */
    BrainIndexWire.BatchResponse indexBatch(BrainIndexWire.BatchRequest request);

    /** {@code POST /internal/v1/index/revoke} 멱등 자산/job 취소 호출. */
    BrainIndexWire.RevokeResponse revoke(BrainIndexWire.RevokeRequest request);
}
