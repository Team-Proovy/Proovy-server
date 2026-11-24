package com.proovy.domain.asset.service;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.entity.StorageCleanupOutbox;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.repository.StorageCleanupOutboxRepository;
import com.proovy.global.infra.gcs.GcsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 단건·다건·노트·회원 삭제 및 confirm 롤백 시 GCS 객체 정리를 영속 outbox로 보장한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StorageCleanupOutboxService {

    private static final int CLAIM_SECONDS = 120;
    private static final int RETRY_DELAY_SECONDS = 60;

    private final StorageCleanupOutboxRepository outboxRepository;
    private final AssetRepository assetRepository;
    private final GcsService gcsService;
    private final PlatformTransactionManager transactionManager;

    public record CleanupTarget(String objectKey, Long generation, LocalDateTime notBefore) {
    }

    /**
     * 삭제 대상 Asset들에서 정리해야 할 모든 GCS 키(원본, 썸네일, staging PUT 키, pendingConfirmed/pendingThumbnail)를 수집한다.
     * PENDING/FAILED 자산처럼 objectKey == stagingKey인 경우에도 서명 쓰기 창 만료 후 전체 키 sweep을 예약한다.
     */
    public List<CleanupTarget> collectTargets(List<Asset> assets) {
        LocalDateTime now = LocalDateTime.now();
        Map<String, CleanupTarget> deduped = new LinkedHashMap<>();

        for (Asset asset : assets) {
            boolean isUnconfirmed = asset.getStatus() == AssetStatus.PENDING || asset.getStatus() == AssetStatus.FAILED;
            String stagingKey = asset.getStagingObjectKey() != null
                    ? asset.getStagingObjectKey()
                    : (isUnconfirmed ? asset.getObjectKey() : null);

            if (!isUnconfirmed || !asset.getObjectKey().equals(stagingKey)) {
                addTarget(deduped, asset.getObjectKey(), null, now);
            }
            if (asset.getThumbnailObjectKey() != null && !asset.getThumbnailObjectKey().equals(asset.getObjectKey())) {
                addTarget(deduped, asset.getThumbnailObjectKey(), null, now);
            }
            if (stagingKey != null) {
                LocalDateTime stagingNotBefore = (asset.getUploadExpiresAt() != null && asset.getUploadExpiresAt().isAfter(now))
                        ? asset.getUploadExpiresAt()
                        : now;
                if (asset.getStagingGeneration() != null) {
                    addTarget(deduped, stagingKey, asset.getStagingGeneration(), now);
                }
                addTarget(deduped, stagingKey, null, stagingNotBefore);
            }
            if (asset.getPendingConfirmedObjectKey() != null
                    && !asset.getPendingConfirmedObjectKey().equals(asset.getObjectKey())) {
                addTarget(deduped, asset.getPendingConfirmedObjectKey(), null, now);
            }
            if (asset.getPendingThumbnailObjectKey() != null
                    && !asset.getPendingThumbnailObjectKey().equals(asset.getThumbnailObjectKey())
                    && !asset.getPendingThumbnailObjectKey().equals(asset.getObjectKey())) {
                addTarget(deduped, asset.getPendingThumbnailObjectKey(), null, now);
            }
        }
        return new ArrayList<>(deduped.values());
    }

    private static void addTarget(Map<String, CleanupTarget> deduped, String key, Long generation, LocalDateTime notBefore) {
        if (key == null || key.isBlank()) {
            return;
        }
        String dedupKey = key + "|" + (generation != null ? generation : "ANY");
        CleanupTarget existing = deduped.get(dedupKey);
        if (existing == null || notBefore.isBefore(existing.notBefore())) {
            deduped.put(dedupKey, new CleanupTarget(key, generation, notBefore));
        }
    }

    /**
     * 현재 트랜잭션 안에서 cleanup outbox에 등록하고, 커밋 후 즉시 삭제 가능한 항목을 best-effort로 실행한다.
     */
    @Transactional
    public void enqueueAndScheduleAfterCommit(List<CleanupTarget> targets) {
        if (targets == null || targets.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        List<StorageCleanupOutbox> saved = new ArrayList<>(targets.size());
        for (CleanupTarget target : targets) {
            if (target.objectKey() == null || target.objectKey().isBlank()) {
                continue;
            }
            saved.add(outboxRepository.save(StorageCleanupOutbox.builder()
                    .objectKey(target.objectKey())
                    .generation(target.generation())
                    .notBefore(target.notBefore() != null ? target.notBefore() : now)
                    .build()));
        }

        List<StorageCleanupOutbox> dueNow = saved.stream()
                .filter(item -> !item.getNotBefore().isAfter(now))
                .toList();
        if (dueNow.isEmpty()) {
            return;
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    processItems(dueNow);
                }
            });
        } else {
            processItems(dueNow);
        }
    }

    /**
     * 별도 트랜잭션(REQUIRES_NEW)으로 outbox에 등록한다 (예: confirm 롤백 시 고아 객체 정리).
     */
    public Long enqueueRequiresNew(String objectKey, Long generation, LocalDateTime notBefore) {
        if (objectKey == null || objectKey.isBlank()) {
            return null;
        }
        StorageCleanupOutbox saved = executeRequiresNew(() -> outboxRepository.saveAndFlush(StorageCleanupOutbox.builder()
                .objectKey(objectKey)
                .generation(generation)
                .notBefore(notBefore != null ? notBefore : LocalDateTime.now())
                .build()));
        return saved != null ? saved.getId() : null;
    }

    /**
     * 현재 트랜잭션 안에서 outbox에 안전망 항목을 등록하고 ID를 반환한다.
     */
    public Long enqueueInCurrentTx(String objectKey, Long generation, LocalDateTime notBefore) {
        if (objectKey == null || objectKey.isBlank()) {
            return null;
        }
        StorageCleanupOutbox saved = outboxRepository.saveAndFlush(StorageCleanupOutbox.builder()
                .objectKey(objectKey)
                .generation(generation)
                .notBefore(notBefore != null ? notBefore : LocalDateTime.now())
                .build());
        return saved.getId();
    }

    public boolean deleteOutboxIfNotClaimedInCurrentTx(Long outboxId) {
        if (outboxId == null) {
            return true;
        }
        return outboxRepository.deleteIfNotClaimed(outboxId, LocalDateTime.now()) > 0;
    }

    public void expediteRequiresNew(Long outboxId) {
        if (outboxId == null) {
            return;
        }
        executeRequiresNew(() -> {
            outboxRepository.findById(outboxId).ifPresent(item -> {
                item.recordFailure(item.getLastError(), LocalDateTime.now());
                outboxRepository.saveAndFlush(item);
            });
            return true;
        });
    }

    public void processDueOutboxItems() {
        LocalDateTime now = LocalDateTime.now();
        List<StorageCleanupOutbox> due = outboxRepository.findDueItems(now);
        if (!due.isEmpty()) {
            processItems(due);
        }
    }

    private void processItems(List<StorageCleanupOutbox> items) {
        for (StorageCleanupOutbox item : items) {
            Long id = item.getId();
            if (id == null) {
                continue;
            }
            String token = UUID.randomUUID().toString();
            Boolean claimed = executeRequiresNew(() -> {
                if (assetRepository != null && assetRepository.existsByThumbnailObjectKey(item.getObjectKey())) {
                    // 이미 ACTIVE 자산의 썸네일로 연결 완료된 키는 안전망 outbox에서 제거하고 GCS 삭제하지 않는다.
                    outboxRepository.deleteById(id);
                    return false;
                }
                LocalDateTime now = LocalDateTime.now();
                return outboxRepository.claimIfDue(id, token, now, now.plusSeconds(CLAIM_SECONDS)) > 0;
            });
            if (!Boolean.TRUE.equals(claimed)) {
                continue;
            }
            try {
                if (item.getGeneration() != null) {
                    gcsService.deleteFile(item.getObjectKey(), item.getGeneration());
                } else {
                    gcsService.deleteFile(item.getObjectKey());
                }
                executeRequiresNew(() -> outboxRepository.deleteIfOwned(id, token) > 0);
            } catch (Exception e) {
                log.warn("[CleanupOutbox] GCS 객체 삭제 실패 (재시도 예약) - id: {}, key: {}, error: {}",
                        id, item.getObjectKey(), e.getMessage());
                String truncated = e.getMessage() != null && e.getMessage().length() > 500
                        ? e.getMessage().substring(0, 500)
                        : e.getMessage();
                executeRequiresNew(() -> {
                    LocalDateTime now = LocalDateTime.now();
                    return outboxRepository.recordFailureIfOwned(
                            id, token, truncated, now.plusSeconds(RETRY_DELAY_SECONDS), now) > 0;
                });
            }
        }
    }

    private <T> T executeRequiresNew(java.util.function.Supplier<T> work) {
        if (transactionManager != null) {
            TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
            requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return requiresNew.execute(status -> work.get());
        }
        return work.get();
    }
}
