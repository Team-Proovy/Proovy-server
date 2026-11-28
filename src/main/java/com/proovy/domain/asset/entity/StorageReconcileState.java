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
 * 배타적 DB lease({@code lease_token}/{@code lease_until})와 단조 증가 {@code cursor_version} CAS로
 * 중복 Job·공개 Server 스케줄러 경합 시 커서 역행이나 유실을 방지한다.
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

    @Column(name = "cursor_version", nullable = false)
    private long cursorVersion;

    @Column(name = "lease_token", length = 64)
    private String leaseToken;

    @Column(name = "lease_until")
    private LocalDateTime leaseUntil;

    @Column(name = "last_run_at")
    private LocalDateTime lastRunAt;

    @Column(name = "last_completed_at")
    private LocalDateTime lastCompletedAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public StorageReconcileState(String reconcilerName, String prefix, String pageToken,
                                 long cursorVersion, String leaseToken, LocalDateTime leaseUntil,
                                 LocalDateTime lastRunAt, LocalDateTime lastCompletedAt, LocalDateTime updatedAt) {
        this.reconcilerName = reconcilerName;
        this.prefix = prefix;
        this.pageToken = pageToken;
        this.cursorVersion = cursorVersion;
        this.leaseToken = leaseToken;
        this.leaseUntil = leaseUntil;
        this.lastRunAt = lastRunAt;
        this.lastCompletedAt = lastCompletedAt;
        this.updatedAt = updatedAt != null ? updatedAt : LocalDateTime.now();
    }
}
