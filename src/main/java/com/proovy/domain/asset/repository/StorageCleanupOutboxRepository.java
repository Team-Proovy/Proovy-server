package com.proovy.domain.asset.repository;

import com.proovy.domain.asset.entity.StorageCleanupOutbox;
import org.springframework.data.jpa.repository.JpaRepository;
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
}
