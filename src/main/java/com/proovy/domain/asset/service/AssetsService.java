package com.proovy.domain.asset.service;

import com.proovy.domain.asset.dto.request.UploadUrlRequest;
import com.proovy.domain.asset.dto.response.AssetDetailResponse;
import com.proovy.domain.asset.dto.response.DownloadUrlResponse;
import com.proovy.domain.asset.dto.response.UploadUrlResponse;

public interface AssetsService {

    /**
     * S3 업로드용 Presigned URL 발급
     * @param userId 사용자 ID
     * @param request 업로드 요청 정보
     * @return Presigned URL 및 Asset 정보
     */
    UploadUrlResponse generateUploadUrl(Long userId, UploadUrlRequest request);

    /**
     * S3 다운로드용 Presigned URL 발급
     * @param userId 사용자 ID
     * @param assetId 자산 ID
     * @return 다운로드 URL 및 Asset 정보
     */
    DownloadUrlResponse generateDownloadUrl(Long userId, Long assetId);

    /**
     * S3 업로드 완료 확인 및 썸네일 생성
     * @param userId 사용자 ID
     * @param assetId 자산 ID
     * @return 업로드 확인 결과 (썸네일 URL 포함)
     */
    AssetDetailResponse confirmUpload(Long userId, Long assetId);

    /**
     * 자산 상세 정보 + OCR 결과 조회
     * @param userId 사용자 ID
     * @param assetId 자산 ID
     * @return 자산 상세 정보
     */
    AssetDetailResponse getAssetDetail(Long userId, Long assetId);

    /**
     * 자산 삭제
     * @param userId 사용자 ID
     * @param assetId 자산 ID
     */
    void deleteAsset(Long userId, Long assetId);

    /**
     * OCR 처리 실패로 상태 변경
     * @param assetId 자산 ID
     */
    void markOcrFailed(Long assetId);

    record BoundedMaintenanceResult(int processed, boolean deferred) {
    }

    /**
     * 타임아웃된 OCR 처리 자산들을 실패로 변경
     */
    void markTimedOutOcrAsFailed();

    /**
     * 지정된 배치 크기와 절대 시간 예산 내에서 타임아웃된 OCR 처리 자산을 실패로 전이한다.
     */
    default BoundedMaintenanceResult markTimedOutOcrAsFailed(
            int batchSize, long timeBudgetMs, java.util.function.LongSupplier nanoTimeSupplier) {
        markTimedOutOcrAsFailed();
        return new BoundedMaintenanceResult(0, false);
    }

    /**
     * Asset 썸네일 정보 업데이트 (별도 트랜잭션)
     * @param assetId 자산 ID
     * @param thumbnailS3Key 썸네일 S3 키
     */
    void updateAssetThumbnail(Long assetId, String thumbnailS3Key);

    /**
     * GCS 정리가 남아 있는 FAILED 업로드 자산을 재시도해 정리한다.
     */
    void cleanupFailedUploadAssets();

    /**
     * 지정된 bounded 페이지/시간 예산 내에서 FAILED·만료 PENDING·staging·outbox·고아 GCS 대조를 수행한다.
     */
    void cleanupFailedUploadAssets(int reconcileMaxPages, long reconcileTimeBudgetMs);

    /**
     * 모든 하위 스토리지 정리 단계와 고아 GCS 대조를 단일 절대 시간 예산 및 배치 상한 내에서 실행한다.
     */
    default BoundedMaintenanceResult cleanupFailedUploadAssetsBounded(
            int reconcileMaxPages, int batchSize, long stageTimeBudgetMs,
            java.util.function.LongSupplier nanoTimeSupplier) {
        cleanupFailedUploadAssets(reconcileMaxPages, stageTimeBudgetMs);
        return new BoundedMaintenanceResult(0, false);
    }
}
