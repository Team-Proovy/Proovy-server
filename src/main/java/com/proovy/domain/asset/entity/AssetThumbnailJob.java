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
 * 비동기 PDF 썸네일 생성의 영속 작업 상태 및 단조 세대({@code generation})·lease·시도 상한 추적 엔티티.
 *
 * <p>각 선점(claim)은 {@code generation}과 {@code attempts}를 원자적으로 증가시킨다.
 * 이를 통해 (1) 만료 후 재개된 구 워커가 승자 워커의 썸네일/intent를 덮어쓰지 못하도록 펜싱하고,
 * (2) 반복 크래시로 인한 무한 재선점 루프가 {@code max_attempts} 상한을 소비하도록 보장한다.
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

    @Column(name = "generation", nullable = false)
    private int generation;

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
    public AssetThumbnailJob(Long assetId, Status status, Integer generation, Integer attempts,
                             Integer maxAttempts, LocalDateTime nextAttemptAt) {
        this.assetId = assetId;
        this.status = status != null ? status : Status.PENDING;
        this.generation = generation != null ? generation : 0;
        this.attempts = attempts != null ? attempts : 0;
        this.maxAttempts = maxAttempts != null ? maxAttempts : DEFAULT_MAX_ATTEMPTS;
        this.nextAttemptAt = nextAttemptAt != null ? nextAttemptAt : LocalDateTime.now();
    }

    public boolean isActivelyOwnedBy(String expectedToken, int expectedGeneration, LocalDateTime now) {
        return this.status == Status.RUNNING
                && expectedToken != null
                && expectedToken.equals(this.claimToken)
                && this.generation == expectedGeneration
                && this.claimedUntil != null
                && !this.claimedUntil.isBefore(now);
    }

    public void markSucceeded(LocalDateTime now) {
        this.status = Status.SUCCEEDED;
        this.claimToken = null;
        this.claimedUntil = null;
        this.lastError = null;
        this.updatedAt = now;
    }
}
