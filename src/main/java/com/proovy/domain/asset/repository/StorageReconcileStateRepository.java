package com.proovy.domain.asset.repository;

import com.proovy.domain.asset.entity.StorageReconcileState;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;

public interface StorageReconcileStateRepository extends JpaRepository<StorageReconcileState, String> {

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            INSERT INTO storage_reconcile_state (
                reconciler_name, prefix, page_token, cursor_version, updated_at
            ) VALUES (
                :reconcilerName, :prefix, NULL, 0, :now
            )
            ON CONFLICT (reconciler_name) DO NOTHING
            """, nativeQuery = true)
    int ensureRowExists(@Param("reconcilerName") String reconcilerName,
                        @Param("prefix") String prefix,
                        @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE StorageReconcileState s
               SET s.leaseToken = :leaseToken,
                   s.leaseUntil = :leaseUntil,
                   s.lastRunAt  = :now,
                   s.updatedAt  = :now
             WHERE s.reconcilerName = :reconcilerName
               AND (s.leaseToken IS NULL OR s.leaseUntil IS NULL OR s.leaseUntil <= :now)
            """)
    int acquireLeaseIfAvailable(@Param("reconcilerName") String reconcilerName,
                                @Param("leaseToken") String leaseToken,
                                @Param("leaseUntil") LocalDateTime leaseUntil,
                                @Param("now") LocalDateTime now);

    /**
     * 현재 배타적 lease 소유자이자 기대하는 {@code cursor_version}을 가진 워커만 커서를 전진·초기화한다.
     * 지연/만료된 구 워커가 후속 워커의 커서를 덮어쓰거나 역행시키는 경합을 원천 차단한다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE StorageReconcileState s
               SET s.prefix          = :prefix,
                   s.pageToken       = :pageToken,
                   s.cursorVersion   = s.cursorVersion + 1,
                   s.leaseUntil      = :renewedLeaseUntil,
                   s.lastRunAt       = :now,
                   s.lastCompletedAt = COALESCE(:completedAt, s.lastCompletedAt),
                   s.updatedAt       = :now
             WHERE s.reconcilerName = :reconcilerName
               AND s.leaseToken     = :leaseToken
               AND s.cursorVersion  = :expectedVersion
               AND s.leaseUntil    >= :now
            """)
    int advanceCursorIfOwned(@Param("reconcilerName") String reconcilerName,
                             @Param("prefix") String prefix,
                             @Param("leaseToken") String leaseToken,
                             @Param("expectedVersion") long expectedVersion,
                             @Param("pageToken") String pageToken,
                             @Param("renewedLeaseUntil") LocalDateTime renewedLeaseUntil,
                             @Param("now") LocalDateTime now,
                             @Param("completedAt") LocalDateTime completedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE StorageReconcileState s
               SET s.leaseToken = NULL,
                   s.leaseUntil = NULL,
                   s.updatedAt  = :now
             WHERE s.reconcilerName = :reconcilerName
               AND s.leaseToken     = :leaseToken
            """)
    int releaseLeaseIfOwned(@Param("reconcilerName") String reconcilerName,
                            @Param("leaseToken") String leaseToken,
                            @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            INSERT INTO storage_reconcile_state (
                reconciler_name, prefix, page_token, cursor_version, lease_token, lease_until, updated_at
            ) VALUES (
                :reconcilerName, :prefix, NULL, 1, NULL, NULL, :now
            )
            ON CONFLICT (reconciler_name) DO UPDATE SET
                prefix         = EXCLUDED.prefix,
                page_token     = NULL,
                cursor_version = storage_reconcile_state.cursor_version + 1,
                lease_token    = NULL,
                lease_until    = NULL,
                updated_at     = EXCLUDED.updated_at
            """, nativeQuery = true)
    int resetCursor(@Param("reconcilerName") String reconcilerName,
                    @Param("prefix") String prefix,
                    @Param("now") LocalDateTime now);
}
