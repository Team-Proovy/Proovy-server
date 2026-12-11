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

@Entity
@Table(name = "storage_cleanup_outbox")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@EntityListeners(AuditingEntityListener.class)
public class StorageCleanupOutbox {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "object_key", nullable = false, length = 500)
    private String objectKey;

    @Column(name = "generation")
    private Long generation;

    @Column(name = "not_before", nullable = false)
    private LocalDateTime notBefore;

    @Column(name = "claimed_until")
    private LocalDateTime claimedUntil;

    @Column(name = "claim_token", length = 64)
    private String claimToken;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Builder
    public StorageCleanupOutbox(String objectKey, Long generation, LocalDateTime notBefore) {
        this.objectKey = objectKey;
        this.generation = generation;
        this.notBefore = notBefore != null ? notBefore : LocalDateTime.now();
        this.attempts = 0;
    }

    public void markClaimed(LocalDateTime until) {
        this.claimedUntil = until;
    }

    public void recordFailure(String errorMessage, LocalDateTime nextRetryAt) {
        this.attempts += 1;
        this.claimedUntil = null;
        this.notBefore = nextRetryAt;
        if (errorMessage != null && errorMessage.length() > 500) {
            this.lastError = errorMessage.substring(0, 500);
        } else {
            this.lastError = errorMessage;
        }
    }
}
