package com.proovy.domain.asset.repository;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public interface AssetRepository extends JpaRepository<Asset, Long> {

    /**
     * 여러 자산 ID로 조회 (일괄 삭제용)
     */
    List<Asset> findAllByIdIn(List<Long> ids);

    /**
     * 특정 사용자의 자산인지 확인
     */
    @Query("SELECT COUNT(a) FROM Asset a WHERE a.id IN :ids AND a.userId = :userId")
    long countByIdInAndUserId(@Param("ids") List<Long> ids, @Param("userId") Long userId);

    /**
     * 특정 사용자의 특정 자산들 조회
     */
    List<Asset> findAllByIdInAndUserId(List<Long> ids, Long userId);

    /**
     * 특정 사용자의 자산 목록 조회
     */
    List<Asset> findAllByUserId(Long userId);

    /**
     * 특정 노트의 자산 목록 조회
     */
    List<Asset> findAllByNoteId(Long noteId);

    /**
     * 특정 노트의 자산 목록 조회 (파일명 검색)
     */
    List<Asset> findAllByNoteIdAndFileNameContainingIgnoreCase(Long noteId, String fileName);

    /**
     * 특정 노트의 자산 ID 목록 조회
     */
    @Query("SELECT a.id FROM Asset a WHERE a.noteId = :noteId")
    List<Long> findIdsByNoteId(@Param("noteId") Long noteId);

    /**
     * 특정 노트의 자산 삭제 (벌크 삭제)
     */
    @Modifying
    @Query("DELETE FROM Asset a WHERE a.noteId = :noteId")
    void deleteByNoteIdInBulk(@Param("noteId") Long noteId);

    /**
     * 특정 노트의 자산 개수 조회
     */
    long countByNoteId(Long noteId);

    /**
     * 여러 노트의 자산 개수를 한 번에 조회 (배치 쿼리)
     * @param noteIds 노트 ID 목록
     * @return Map<노트ID, 자산개수>
     */
    @Query("SELECT a.noteId AS noteId, COUNT(a) AS count " +
           "FROM Asset a " +
           "WHERE a.noteId IN :noteIds " +
           "AND a.purpose = com.proovy.domain.asset.entity.AssetPurpose.NOTE_ASSET " +
           "AND a.status <> com.proovy.domain.asset.entity.AssetStatus.FAILED " +
           "GROUP BY a.noteId")
    List<Map<String, Object>> countByNoteIdIn(@Param("noteIds") List<Long> noteIds);

    /**
     * 특정 노트의 특정 상태 NOTE_ASSET 파일 크기 합계 조회 (TURN_ATTACHMENT 제외)
     */
    @Query("SELECT COALESCE(SUM(a.fileSize), 0) FROM Asset a " +
           "WHERE a.noteId = :noteId " +
           "AND a.purpose = com.proovy.domain.asset.entity.AssetPurpose.NOTE_ASSET " +
           "AND a.status = :status")
    Long sumFileSizeByNoteIdAndStatus(@Param("noteId") Long noteId, @Param("status") AssetStatus status);

    /**
     * 특정 노트의 만료되지 않은 PENDING NOTE_ASSET 파일 크기 합계 조회 (만료 예약 제외)
     */
    @Query("SELECT COALESCE(SUM(a.fileSize), 0) FROM Asset a " +
           "WHERE a.noteId = :noteId " +
           "AND a.purpose = com.proovy.domain.asset.entity.AssetPurpose.NOTE_ASSET " +
           "AND a.status = com.proovy.domain.asset.entity.AssetStatus.PENDING " +
           "AND (a.uploadExpiresAt IS NULL OR a.uploadExpiresAt >= :cutoff)")
    Long sumUnexpiredPendingFileSizeByNoteId(@Param("noteId") Long noteId, @Param("cutoff") LocalDateTime cutoff);

    /**
     * 특정 노트의 유효(미만료 또는 활성/레거시 승격 진행 중) PENDING NOTE_ASSET 파일 크기 합계 조회.
     * 만료되고 활성 승격 lease가 없는 PENDING 행은 제외하고,
     * 만료 경계를 넘겼더라도 활성 승격 lease 또는 구버전 무lease 승격 intent가 남아 있는 행은 512MiB 쿼터에 포함한다.
     */
    @Query("SELECT COALESCE(SUM(a.fileSize), 0) FROM Asset a " +
           "WHERE a.noteId = :noteId " +
           "AND a.purpose = com.proovy.domain.asset.entity.AssetPurpose.NOTE_ASSET " +
           "AND a.status = com.proovy.domain.asset.entity.AssetStatus.PENDING " +
           "AND (a.uploadExpiresAt IS NULL " +
           "     OR a.uploadExpiresAt >= :cutoff " +
           "     OR (a.promotionClaimedUntil IS NOT NULL AND a.promotionClaimedUntil >= :now) " +
           "     OR (a.pendingConfirmedObjectKey IS NOT NULL AND a.promotionClaimedUntil IS NULL))")
    Long sumReservablePendingFileSizeByNoteId(@Param("noteId") Long noteId,
                                              @Param("cutoff") LocalDateTime cutoff,
                                              @Param("now") LocalDateTime now);

    /**
     * 확정 유예 기간이 만료되고 활성 승격 lease(또는 구버전 무토큰/무lease 승격 intent)가 없는 PENDING 자산 목록 조회
     */
    @Query("SELECT a FROM Asset a " +
           "WHERE a.noteId = :noteId " +
           "AND a.status = com.proovy.domain.asset.entity.AssetStatus.PENDING " +
           "AND a.uploadExpiresAt IS NOT NULL " +
           "AND a.uploadExpiresAt < :cutoff " +
           "AND ((a.pendingConfirmedObjectKey IS NULL AND a.promotionClaimedUntil IS NULL) " +
           "     OR (a.promotionClaimedUntil IS NOT NULL AND a.promotionClaimedUntil < :now))")
    List<Asset> findExpiredPendingByNoteId(@Param("noteId") Long noteId,
                                           @Param("cutoff") LocalDateTime cutoff,
                                           @Param("now") LocalDateTime now);

    @Query("SELECT a FROM Asset a " +
           "WHERE a.status = com.proovy.domain.asset.entity.AssetStatus.PENDING " +
           "AND a.uploadExpiresAt IS NOT NULL " +
           "AND a.uploadExpiresAt < :cutoff " +
           "AND ((a.pendingConfirmedObjectKey IS NULL AND a.promotionClaimedUntil IS NULL) " +
           "     OR (a.promotionClaimedUntil IS NOT NULL AND a.promotionClaimedUntil < :now)) " +
           "ORDER BY a.id ASC")
    List<Asset> findExpiredPendingAssets(@Param("cutoff") LocalDateTime cutoff, @Param("now") LocalDateTime now);

    @Query("SELECT a FROM Asset a " +
           "WHERE a.status = com.proovy.domain.asset.entity.AssetStatus.PENDING " +
           "AND a.uploadExpiresAt IS NOT NULL " +
           "AND a.uploadExpiresAt < :cutoff " +
           "AND ((a.pendingConfirmedObjectKey IS NULL AND a.promotionClaimedUntil IS NULL) " +
           "     OR (a.promotionClaimedUntil IS NOT NULL AND a.promotionClaimedUntil < :now)) " +
           "ORDER BY a.id ASC")
    List<Asset> findExpiredPendingAssets(@Param("cutoff") LocalDateTime cutoff,
                                         @Param("now") LocalDateTime now,
                                         Pageable pageable);

    /**
     * 특정 사용자의 ACTIVE 상태 NOTE_ASSET 파일 크기 합계 조회 (TURN_ATTACHMENT 제외)
     * (PENDING, FAILED 상태는 실제 S3에 저장되지 않으므로 제외)
     */
    @Query("SELECT COALESCE(SUM(a.fileSize), 0) FROM Asset a " +
           "WHERE a.userId = :userId " +
           "AND a.purpose = com.proovy.domain.asset.entity.AssetPurpose.NOTE_ASSET " +
           "AND a.status = com.proovy.domain.asset.entity.AssetStatus.ACTIVE")
    Long sumFileSizeByUserId(@Param("userId") Long userId);

    /**
     * OCR 상태가 특정 값이고 updatedAt이 특정 시각 이전인 자산 목록 조회 (타임아웃 처리용)
     */
    List<Asset> findByOcrStatusAndUpdatedAtBefore(Asset.OcrStatus ocrStatus, LocalDateTime threshold);

    List<Asset> findByOcrStatusAndUpdatedAtBeforeOrderByUpdatedAtAscIdAsc(
            Asset.OcrStatus ocrStatus, LocalDateTime threshold, Pageable pageable);

    /**
     * 특정 상태의 자산 목록 조회 (FAILED 업로드 GCS 정리 재시도 등)
     */
    List<Asset> findByStatus(AssetStatus status);

    List<Asset> findByStatusOrderByIdAsc(AssetStatus status, Pageable pageable);

    /**
     * 확정 승격 intent가 남아 있는 자산 목록 조회 (롤백/단절로 인한 고아 confirmed 객체 정리)
     */
    List<Asset> findByPendingConfirmedObjectKeyIsNotNull();

    List<Asset> findByPendingConfirmedObjectKeyIsNotNullOrderByIdAsc(Pageable pageable);

    /**
     * staging 객체 정리가 아직 끝나지 않은 자산 목록 조회
     */
    List<Asset> findByStagingObjectKeyIsNotNull();

    List<Asset> findByStagingObjectKeyIsNotNullOrderByIdAsc(Pageable pageable);

    /**
     * 특정 사용자의 모든 자산 삭제 (회원 탈퇴용)
     */
    void deleteAllByUserId(Long userId);

    /**
     * 승격 시도 원자적 선점 (PENDING 상태이고, 미선점이거나 신규 lease가 만료된 경우에만 선점 성공).
     * 구버전(edb9ae0)의 무토큰/무lease 승격 intent(pendingConfirmedObjectKey != null && promotionClaimedUntil == null)는
     * 회수하지 않으며, 선점 시 @Version을 증가시켜 오래된 JPA 엔티티의 낙관적 락 커밋을 차단한다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Asset a " +
           "SET a.pendingConfirmedObjectKey = :confirmedKey, " +
           "    a.pendingThumbnailObjectKey = :pendingThumbKey, " +
           "    a.stagingObjectKey = :stagingKey, " +
           "    a.stagingGeneration = :stagingGen, " +
           "    a.promotionToken = :token, " +
           "    a.promotionClaimedUntil = :claimedUntil, " +
           "    a.version = COALESCE(a.version, 0) + 1 " +
           "WHERE a.id = :assetId " +
           "  AND a.status = com.proovy.domain.asset.entity.AssetStatus.PENDING " +
           "  AND ((a.pendingConfirmedObjectKey IS NULL AND a.promotionClaimedUntil IS NULL) " +
           "       OR (a.promotionClaimedUntil IS NOT NULL AND a.promotionClaimedUntil < :now))")
    int claimPromotionIntentIfAvailable(@Param("assetId") Long assetId,
                                        @Param("confirmedKey") String confirmedKey,
                                        @Param("pendingThumbKey") String pendingThumbKey,
                                        @Param("stagingKey") String stagingKey,
                                        @Param("stagingGen") Long stagingGen,
                                        @Param("token") String token,
                                        @Param("now") LocalDateTime now,
                                        @Param("claimedUntil") LocalDateTime claimedUntil);

    /**
     * Reconciler가 만료된 신규 lease 승격 행만 원자적으로 선점한다(구버전 무lease intent는 제외).
     * 선점 시 @Version을 함께 증가시켜 구버전/구스냅샷 엔티티의 사후 커밋을 차단한다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Asset a " +
           "SET a.promotionToken = :reconcileToken, " +
           "    a.promotionClaimedUntil = :reconcileUntil, " +
           "    a.version = COALESCE(a.version, 0) + 1 " +
           "WHERE a.id = :assetId " +
           "  AND a.status = com.proovy.domain.asset.entity.AssetStatus.PENDING " +
           "  AND a.pendingConfirmedObjectKey = :pendingKey " +
           "  AND a.promotionClaimedUntil IS NOT NULL " +
           "  AND a.promotionClaimedUntil < :now")
    int claimExpiredPromotionForCleanup(@Param("assetId") Long assetId,
                                        @Param("pendingKey") String pendingKey,
                                        @Param("reconcileToken") String reconcileToken,
                                        @Param("now") LocalDateTime now,
                                        @Param("reconcileUntil") LocalDateTime reconcileUntil);

    /**
     * 선점 토큰을 가진 호출자(승격 또는 reconciler)만 pending intent를 비운다(@Version 함께 증가).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Asset a " +
           "SET a.pendingConfirmedObjectKey = NULL, " +
           "    a.pendingThumbnailObjectKey = NULL, " +
           "    a.promotionToken = NULL, " +
           "    a.promotionClaimedUntil = NULL, " +
           "    a.version = COALESCE(a.version, 0) + 1 " +
           "WHERE a.id = :assetId AND a.promotionToken = :token")
    int clearPendingPromotionIfTokenMatches(@Param("assetId") Long assetId, @Param("token") String token);

    /**
     * 특정 키가 현재 ACTIVE 자산의 원본 또는 썸네일로 연결되어 있는지 확인한다.
     */
    boolean existsByStatusAndObjectKey(AssetStatus status, String objectKey);

    boolean existsByStatusAndThumbnailObjectKey(AssetStatus status, String thumbnailObjectKey);

    /**
     * 특정 GCS 키가 어떤 Asset(활성/대기/승격 intent/썸네일)에라도 참조되고 있는지 확인한다.
     */
    @Query("SELECT CASE WHEN COUNT(a) > 0 THEN true ELSE false END FROM Asset a " +
           "WHERE a.objectKey = :key " +
           "   OR a.thumbnailObjectKey = :key " +
           "   OR a.pendingConfirmedObjectKey = :key " +
           "   OR a.pendingThumbnailObjectKey = :key")
    boolean existsAnyReferenceToKey(@Param("key") String key);

    /**
     * 페이지 단위 고아 대조용 배치 키 참조 조회.
     * 반환 컬럼: [objectKey, thumbnailObjectKey, pendingConfirmedObjectKey, pendingThumbnailObjectKey, status]
     */
    @Query("SELECT a.objectKey, a.thumbnailObjectKey, a.pendingConfirmedObjectKey, a.pendingThumbnailObjectKey, a.status " +
           "FROM Asset a " +
           "WHERE a.objectKey IN :keys " +
           "   OR a.thumbnailObjectKey IN :keys " +
           "   OR a.pendingConfirmedObjectKey IN :keys " +
           "   OR a.pendingThumbnailObjectKey IN :keys")
    List<Object[]> findKeyReferencesIn(@Param("keys") java.util.Collection<String> keys);

    /**
     * 두 안전망 outbox가 모두 소진되어 영구 연결 불가해진 비동기 썸네일 시도의 pending 표식만 조건부 해제한다.
     * 후발 시도가 다른 키로 교체한 경우에는 WHERE 조건이 불일치해 건드리지 않는다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Asset a " +
           "SET a.pendingThumbnailObjectKey = NULL " +
           "WHERE a.status = com.proovy.domain.asset.entity.AssetStatus.ACTIVE " +
           "  AND a.pendingThumbnailObjectKey = :key")
    int clearAbandonedActivePendingThumbnail(@Param("key") String key);

    /**
     * 외부 GCS 업로드 직전 현재 승격 시도 토큰·키·lease가 아직 유효한지 확인한다(pre-write fence).
     */
    @Query("SELECT CASE WHEN COUNT(a) > 0 THEN true ELSE false END FROM Asset a " +
           "WHERE a.id = :assetId " +
           "  AND a.status = com.proovy.domain.asset.entity.AssetStatus.PENDING " +
           "  AND a.promotionToken = :token " +
           "  AND a.pendingConfirmedObjectKey = :confirmedKey " +
           "  AND a.promotionClaimedUntil IS NOT NULL " +
           "  AND a.promotionClaimedUntil >= :now")
    boolean existsActivePromotionClaim(@Param("assetId") Long assetId,
                                       @Param("token") String token,
                                       @Param("confirmedKey") String confirmedKey,
                                       @Param("now") LocalDateTime now);

    /**
     * 비동기 썸네일 업로드 직전 현재 시도가 ACTIVE 자산의 유효한 pending 소유자인지 확인한다.
     */
    boolean existsByIdAndStatusAndPendingThumbnailObjectKey(Long id, AssetStatus status, String pendingThumbnailObjectKey);

    /**
     * 승격 최종화: PENDING + promotionToken + pendingConfirmedObjectKey + 유효 lease 조건을 만족할 때만 ATOMIC하게 ACTIVE로 전이한다.
     * updatedAt도 함께 갱신해 오래된 PENDING이 OCR 타임아웃 대상으로 오인되지 않도록 한다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Asset a " +
           "SET a.status = com.proovy.domain.asset.entity.AssetStatus.ACTIVE, " +
           "    a.objectKey = :confirmedKey, " +
           "    a.sha256 = :sha256, " +
           "    a.fileSize = :actualFileSize, " +
           "    a.pageCount = :pageCount, " +
           "    a.pixelWidth = :pixelWidth, " +
           "    a.pixelHeight = :pixelHeight, " +
           "    a.pixelCount = :pixelCount, " +
           "    a.ocrStatus = com.proovy.domain.asset.entity.Asset$OcrStatus.processing, " +
           "    a.updatedAt = :now, " +
           "    a.pendingConfirmedObjectKey = NULL, " +
           "    a.pendingThumbnailObjectKey = NULL, " +
           "    a.promotionToken = NULL, " +
           "    a.promotionClaimedUntil = NULL, " +
           "    a.version = COALESCE(a.version, 0) + 1 " +
           "WHERE a.id = :assetId " +
           "  AND a.status = com.proovy.domain.asset.entity.AssetStatus.PENDING " +
           "  AND a.promotionToken = :token " +
           "  AND a.pendingConfirmedObjectKey = :confirmedKey " +
           "  AND a.promotionClaimedUntil IS NOT NULL " +
           "  AND a.promotionClaimedUntil >= :now")
    int activateIfPendingAndTokenMatches(@Param("assetId") Long assetId,
                                         @Param("token") String token,
                                         @Param("now") LocalDateTime now,
                                         @Param("confirmedKey") String confirmedKey,
                                         @Param("sha256") String sha256,
                                         @Param("actualFileSize") long actualFileSize,
                                         @Param("pageCount") Integer pageCount,
                                         @Param("pixelWidth") Integer pixelWidth,
                                         @Param("pixelHeight") Integer pixelHeight,
                                         @Param("pixelCount") Long pixelCount);
}
