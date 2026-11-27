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
                reconciler_name, prefix, page_token, last_run_at, last_completed_at, updated_at
            ) VALUES (
                :reconcilerName, :prefix, :pageToken, :now, :completedAt, :now
            )
            ON CONFLICT (reconciler_name) DO UPDATE SET
                prefix = EXCLUDED.prefix,
                page_token = EXCLUDED.page_token,
                last_run_at = EXCLUDED.last_run_at,
                last_completed_at = COALESCE(EXCLUDED.last_completed_at, storage_reconcile_state.last_completed_at),
                updated_at = EXCLUDED.updated_at
            """, nativeQuery = true)
    int upsertCursor(@Param("reconcilerName") String reconcilerName,
                     @Param("prefix") String prefix,
                     @Param("pageToken") String pageToken,
                     @Param("now") LocalDateTime now,
                     @Param("completedAt") LocalDateTime completedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            INSERT INTO storage_reconcile_state (
                reconciler_name, prefix, page_token, updated_at
            ) VALUES (
                :reconcilerName, :prefix, NULL, :now
            )
            ON CONFLICT (reconciler_name) DO UPDATE SET
                prefix = EXCLUDED.prefix,
                page_token = NULL,
                updated_at = EXCLUDED.updated_at
            """, nativeQuery = true)
    int resetCursor(@Param("reconcilerName") String reconcilerName,
                    @Param("prefix") String prefix,
                    @Param("now") LocalDateTime now);
}
