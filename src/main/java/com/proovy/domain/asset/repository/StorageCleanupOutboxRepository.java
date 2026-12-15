package com.proovy.domain.asset.repository;

import com.proovy.domain.asset.entity.StorageCleanupOutbox;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface StorageCleanupOutboxRepository extends JpaRepository<StorageCleanupOutbox, Long> {

    @Query("SELECT o FROM StorageCleanupOutbox o " +
           "WHERE o.notBefore <= :now " +
           "AND (o.claimedUntil IS NULL OR o.claimedUntil <= :now) " +
           "ORDER BY o.id ASC")
    List<StorageCleanupOutbox> findDueItems(@Param("now") LocalDateTime now);

    @Query("SELECT o FROM StorageCleanupOutbox o " +
           "WHERE o.notBefore <= :now " +
           "AND (o.claimedUntil IS NULL OR o.claimedUntil <= :now) " +
           "ORDER BY o.id ASC")
    List<StorageCleanupOutbox> findDueItems(@Param("now") LocalDateTime now, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE StorageCleanupOutbox o " +
           "SET o.claimedUntil = :claimUntil, o.claimToken = :token, o.updatedAt = :now " +
           "WHERE o.id = :id " +
           "AND o.notBefore <= :now " +
           "AND (o.claimedUntil IS NULL OR o.claimedUntil <= :now)")
    int claimIfDue(@Param("id") Long id,
                   @Param("token") String token,
                   @Param("now") LocalDateTime now,
                   @Param("claimUntil") LocalDateTime claimUntil);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM StorageCleanupOutbox o WHERE o.id = :id AND o.claimToken = :token")
    int deleteIfOwned(@Param("id") Long id, @Param("token") String token);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM StorageCleanupOutbox o " +
           "WHERE o.id = :id " +
           "  AND o.claimToken IS NULL " +
           "  AND o.claimedUntil IS NULL " +
           "  AND o.attempts = 0")
    int deleteIfNeverClaimed(@Param("id") Long id);

    @Query("SELECT CASE WHEN COUNT(o) > 0 THEN true ELSE false END FROM StorageCleanupOutbox o " +
           "WHERE o.id = :id " +
           "  AND o.claimToken IS NULL " +
           "  AND o.claimedUntil IS NULL " +
           "  AND o.attempts = 0")
    boolean existsNeverClaimed(@Param("id") Long id);

    boolean existsByObjectKey(String objectKey);

    @Query("SELECT DISTINCT o.objectKey FROM StorageCleanupOutbox o WHERE o.objectKey IN :keys")
    List<String> findObjectKeysIn(@Param("keys") java.util.Collection<String> keys);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE StorageCleanupOutbox o " +
           "SET o.attempts = o.attempts + 1, " +
           "    o.claimedUntil = NULL, " +
           "    o.claimToken = NULL, " +
           "    o.notBefore = :nextRetryAt, " +
           "    o.lastError = :errorMessage, " +
           "    o.updatedAt = :now " +
           "WHERE o.id = :id AND o.claimToken = :token")
    int recordFailureIfOwned(@Param("id") Long id,
                             @Param("token") String token,
                             @Param("errorMessage") String errorMessage,
                             @Param("nextRetryAt") LocalDateTime nextRetryAt,
                             @Param("now") LocalDateTime now);
}
