package com.proovy.domain.asset.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * GCS 고아 객체 대조 스캐너의 페이지 커서 영속 상태.
 * 인스턴스 재기동·scale-to-zero 이후에도 첫 페이지부터 반복 스캔하지 않고 마지막 완료 페이지 다음부터 이어 스캔한다.
 */
@Entity
@Table(name = "storage_reconcile_state")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class StorageReconcileState {

    @Id
    @Column(name = "reconciler_name", nullable = false, length = 64)
    private String reconcilerName;

    @Column(name = "prefix", nullable = false, length = 255)
    private String prefix;

    @Column(name = "page_token", columnDefinition = "TEXT")
    private String pageToken;

    @Column(name = "last_run_at")
    private LocalDateTime lastRunAt;

    @Column(name = "last_completed_at")
    private LocalDateTime lastCompletedAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public StorageReconcileState(String reconcilerName, String prefix, String pageToken,
                                 LocalDateTime lastRunAt, LocalDateTime lastCompletedAt, LocalDateTime updatedAt) {
        this.reconcilerName = reconcilerName;
        this.prefix = prefix;
        this.pageToken = pageToken;
        this.lastRunAt = lastRunAt;
        this.lastCompletedAt = lastCompletedAt;
        this.updatedAt = updatedAt != null ? updatedAt : LocalDateTime.now();
    }
}
