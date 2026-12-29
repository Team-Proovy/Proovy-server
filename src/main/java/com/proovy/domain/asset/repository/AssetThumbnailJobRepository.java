package com.proovy.domain.asset.repository;

import com.proovy.domain.asset.entity.AssetThumbnailJob;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface AssetThumbnailJobRepository extends JpaRepository<AssetThumbnailJob, Long> {

    Optional<AssetThumbnailJob> findByAssetId(Long assetId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT j FROM AssetThumbnailJob j WHERE j.id = :id")
    Optional<AssetThumbnailJob> findByIdForUpdate(@Param("id") Long id);

    @Query("""
            SELECT j FROM AssetThumbnailJob j
            WHERE j.attempts < j.maxAttempts
              AND ((j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.PENDING
                    AND j.nextAttemptAt <= :now)
                   OR (j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.RUNNING
                       AND (j.claimedUntil IS NULL OR j.claimedUntil <= :now)))
            ORDER BY j.nextAttemptAt ASC, j.id ASC
            """)
    List<AssetThumbnailJob> findDueJobs(@Param("now") LocalDateTime now, Pageable pageable);

    default List<AssetThumbnailJob> findDueJobs(LocalDateTime now, int limit) {
        return findDueJobs(now, PageRequest.of(0, Math.max(1, limit)));
    }

    /**
     * 크래시/강제 종료로 lease가 만료되었고 이미 {@code max_attempts}를 모두 소진한 RUNNING 작업을
     * bounded 배치({@code FOR UPDATE SKIP LOCKED LIMIT :batchSize})로 FAILED 확정한다.
     * (무한 크래시 재선점 루프 및 무제한 테이블 잠금 방지)
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            WITH target AS (
                SELECT id
                FROM asset_thumbnail_jobs
                WHERE status = 'RUNNING'
                  AND (claimed_until IS NULL OR claimed_until <= :now)
                  AND attempts >= max_attempts
                ORDER BY claimed_until ASC NULLS FIRST, id ASC
                FOR UPDATE SKIP LOCKED
                LIMIT :batchSize
            )
            UPDATE asset_thumbnail_jobs j
            SET status = 'FAILED',
                claim_token = NULL,
                claimed_until = NULL,
                last_error = COALESCE(j.last_error, 'Lease expired after reaching max attempts'),
                updated_at = :now
            FROM target
            WHERE j.id = target.id
            """, nativeQuery = true)
    int markExhaustedExpiredRunningJobsFailedBounded(@Param("now") LocalDateTime now,
                                                     @Param("batchSize") int batchSize);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            INSERT INTO asset_thumbnail_jobs (
                asset_id, status, generation, attempts, max_attempts, next_attempt_at, created_at, updated_at
            ) VALUES (
                :assetId, 'PENDING', 0, 0, :maxAttempts, :now, :now, :now
            )
            ON CONFLICT (asset_id) DO NOTHING
            """, nativeQuery = true)
    int enqueueIfAbsent(@Param("assetId") Long assetId,
                        @Param("maxAttempts") int maxAttempts,
                        @Param("now") LocalDateTime now);

    /**
     * 명시적 복구 재실행(운영/수동 replay): FAILED 상태 작업을 PENDING으로 되돌리고 시도 횟수를 초기화하되
     * 단조 {@code generation}은 유지(감소 금지)하여 구 세대 워커의 뒤늦은 쓰기를 계속 차단한다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE AssetThumbnailJob j
            SET j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.PENDING,
                j.attempts = 0,
                j.claimToken = NULL,
                j.claimedUntil = NULL,
                j.nextAttemptAt = :now,
                j.lastError = NULL,
                j.updatedAt = :now
            WHERE j.assetId = :assetId
              AND j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.FAILED
            """)
    int resetFailedForReplay(@Param("assetId") Long assetId, @Param("now") LocalDateTime now);

    /**
     * 선점 시 {@code generation}과 {@code attempts}를 원자적으로 1 증가시킨다.
     * 크래시만 반복되어도 {@code attempts < maxAttempts} 상한을 정확히 소비한다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE AssetThumbnailJob j
            SET j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.RUNNING,
                j.generation = j.generation + 1,
                j.attempts = j.attempts + 1,
                j.claimToken = :token,
                j.claimedUntil = :claimedUntil,
                j.updatedAt = :now
            WHERE j.id = :id
              AND j.attempts < j.maxAttempts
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
                j.generation = j.generation + 1,
                j.attempts = j.attempts + 1,
                j.claimToken = :token,
                j.claimedUntil = :claimedUntil,
                j.updatedAt = :now
            WHERE j.assetId = :assetId
              AND j.attempts < j.maxAttempts
              AND ((j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.PENDING
                    AND j.nextAttemptAt <= :now)
                   OR (j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.RUNNING
                       AND (j.claimedUntil IS NULL OR j.claimedUntil <= :now)))
            """)
    int claimByAssetIdIfDue(@Param("assetId") Long assetId,
                            @Param("token") String token,
                            @Param("now") LocalDateTime now,
                            @Param("claimedUntil") LocalDateTime claimedUntil);

    @Query("""
            SELECT CASE WHEN COUNT(j) > 0 THEN true ELSE false END
            FROM AssetThumbnailJob j
            WHERE j.id = :id
              AND j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.RUNNING
              AND j.claimToken = :token
              AND j.generation = :generation
              AND j.claimedUntil IS NOT NULL
              AND j.claimedUntil >= :now
            """)
    boolean existsActiveClaim(@Param("id") Long id,
                              @Param("token") String token,
                              @Param("generation") int generation,
                              @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE AssetThumbnailJob j
            SET j.status = com.proovy.domain.asset.entity.AssetThumbnailJob$Status.SUCCEEDED,
                j.claimToken = NULL,
                j.claimedUntil = NULL,
                j.lastError = NULL,
                j.updatedAt = :now
            WHERE j.id = :id
              AND j.claimToken = :token
              AND j.generation = :generation
            """)
    int markSucceededIfOwned(@Param("id") Long id,
                             @Param("token") String token,
                             @Param("generation") int generation,
                             @Param("now") LocalDateTime now);

    /**
     * 시도 횟수는 선점(claim) 시 이미 증가했으므로 실패 기록 시 중복 증가시키지 않고
     * {@code terminal || attempts >= maxAttempts} 기준으로 FAILED 또는 재시도 PENDING 전이만 수행한다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE AssetThumbnailJob j
            SET j.status = CASE
                    WHEN :terminal = true OR j.attempts >= j.maxAttempts
                        THEN com.proovy.domain.asset.entity.AssetThumbnailJob$Status.FAILED
                    ELSE com.proovy.domain.asset.entity.AssetThumbnailJob$Status.PENDING
                END,
                j.claimToken = NULL,
                j.claimedUntil = NULL,
                j.nextAttemptAt = :nextAttemptAt,
                j.lastError = :lastError,
                j.updatedAt = :now
            WHERE j.id = :id
              AND j.claimToken = :token
              AND j.generation = :generation
            """)
    int recordFailureIfOwned(@Param("id") Long id,
                             @Param("token") String token,
                             @Param("generation") int generation,
                             @Param("terminal") boolean terminal,
                             @Param("lastError") String lastError,
                             @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                             @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM AssetThumbnailJob j WHERE j.id = :id AND j.claimToken = :token AND j.generation = :generation")
    int deleteIfOwned(@Param("id") Long id, @Param("token") String token, @Param("generation") int generation);
}
