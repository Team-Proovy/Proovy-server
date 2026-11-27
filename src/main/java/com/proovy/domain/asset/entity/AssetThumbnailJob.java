package com.proovy.domain.asset.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * 비동기 PDF 썸네일 생성의 영속 작업 상태 및 재시도·lease 추적 엔티티.
 * confirmUpload 직후 인스턴스가 SIGTERM/종료되더라도 유지보수 Job 또는 워커가 썸네일 생성을 재개할 수 있게 한다.
 */
@Entity
@Table(name = "asset_thumbnail_jobs")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@EntityListeners(AuditingEntityListener.class)
public class AssetThumbnailJob {

    public static final int DEFAULT_MAX_ATTEMPTS = 5;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "asset_id", nullable = false, unique = true)
    private Long assetId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private Status status;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "max_attempts", nullable = false)
    private int maxAttempts;

    @Column(name = "next_attempt_at", nullable = false)
    private LocalDateTime nextAttemptAt;

    @Column(name = "claimed_until")
    private LocalDateTime claimedUntil;

    @Column(name = "claim_token", length = 64)
    private String claimToken;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public enum Status {
        PENDING,
        RUNNING,
        SUCCEEDED,
        FAILED
    }

    @Builder
    public AssetThumbnailJob(Long assetId, Status status, Integer attempts, Integer maxAttempts,
                             LocalDateTime nextAttemptAt) {
        this.assetId = assetId;
        this.status = status != null ? status : Status.PENDING;
        this.attempts = attempts != null ? attempts : 0;
        this.maxAttempts = maxAttempts != null ? maxAttempts : DEFAULT_MAX_ATTEMPTS;
        this.nextAttemptAt = nextAttemptAt != null ? nextAttemptAt : LocalDateTime.now();
    }
}
