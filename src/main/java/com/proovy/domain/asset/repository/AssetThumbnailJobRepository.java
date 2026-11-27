package com.proovy.domain.asset.repository;

import com.proovy.domain.asset.entity.AssetThumbnailJob;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface AssetThumbnailJobRepository extends JpaRepository<AssetThumbnailJob, Long> {

    Optional<AssetThumbnailJob> findByAssetId(Long assetId);

    @Query("""
            SELECT j FROM AssetThumbnailJob j
            WHERE (j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.PENDING
                   AND j.nextAttemptAt <= :now)
               OR (j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.RUNNING
                   AND (j.claimedUntil IS NULL OR j.claimedUntil <= :now))
            ORDER BY j.nextAttemptAt ASC, j.id ASC
            """)
    List<AssetThumbnailJob> findDueJobs(@Param("now") LocalDateTime now, Pageable pageable);

    default List<AssetThumbnailJob> findDueJobs(LocalDateTime now, int limit) {
        return findDueJobs(now, PageRequest.of(0, Math.max(1, limit)));
    }

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            INSERT INTO asset_thumbnail_jobs (
                asset_id, status, attempts, max_attempts, next_attempt_at, created_at, updated_at
            ) VALUES (
                :assetId, 'PENDING', 0, :maxAttempts, :now, :now, :now
            )
            ON CONFLICT (asset_id) DO NOTHING
            """, nativeQuery = true)
    int enqueueIfAbsent(@Param("assetId") Long assetId,
                        @Param("maxAttempts") int maxAttempts,
                        @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE AssetThumbnailJob j
            SET j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.RUNNING,
                j.claimToken = :token,
                j.claimedUntil = :claimedUntil,
                j.updatedAt = :now
            WHERE j.id = :id
              AND ((j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.PENDING
                    AND j.nextAttemptAt <= :now)
                   OR (j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.RUNNING
                       AND (j.claimedUntil IS NULL OR j.claimedUntil <= :now)))
            """)
    int claimIfDue(@Param("id") Long id,
                   @Param("token") String token,
                   @Param("now") LocalDateTime now,
                   @Param("claimedUntil") LocalDateTime claimedUntil);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE AssetThumbnailJob j
            SET j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.RUNNING,
                j.claimToken = :token,
                j.claimedUntil = :claimedUntil,
                j.updatedAt = :now
            WHERE j.assetId = :assetId
              AND ((j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.PENDING
                    AND j.nextAttemptAt <= :now)
                   OR (j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.RUNNING
                       AND (j.claimedUntil IS NULL OR j.claimedUntil <= :now)))
            """)
    int claimByAssetIdIfDue(@Param("assetId") Long assetId,
                            @Param("token") String token,
                            @Param("now") LocalDateTime now,
                            @Param("claimedUntil") LocalDateTime claimedUntil);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE AssetThumbnailJob j
            SET j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.SUCCEEDED,
                j.claimToken = NULL,
                j.claimedUntil = NULL,
                j.lastError = NULL,
                j.updatedAt = :now
            WHERE j.id = :id AND j.claimToken = :token
            """)
    int markSucceededIfOwned(@Param("id") Long id,
                             @Param("token") String token,
                             @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE AssetThumbnailJob j
            SET j.status = CASE
                    WHEN :terminal = true OR j.attempts + 1 >= j.maxAttempts
                        THEN com.proovy.domain.asset.entity.AssetThumbnailJob$Status.FAILED
                    ELSE com.proovy.domain.asset.entity.AssetThumbnailJob$Status.PENDING
                END,
                j.attempts = j.attempts + 1,
                j.claimToken = NULL,
                j.claimedUntil = NULL,
                j.nextAttemptAt = :nextAttemptAt,
                j.lastError = :lastError,
                j.updatedAt = :now
            WHERE j.id = :id AND j.claimToken = :token
            """)
    int recordFailureIfOwned(@Param("id") Long id,
                             @Param("token") String token,
                             @Param("terminal") boolean terminal,
                             @Param("lastError") String lastError,
                             @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                             @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM AssetThumbnailJob j WHERE j.id = :id AND j.claimToken = :token")
    int deleteIfOwned(@Param("id") Long id, @Param("token") String token);
}
