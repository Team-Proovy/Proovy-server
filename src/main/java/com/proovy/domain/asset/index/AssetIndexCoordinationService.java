package com.proovy.domain.asset.index;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.run.brain.NoteAssetIndexStatus;
import com.proovy.global.infra.brain.BrainIndexCallException;
import com.proovy.global.infra.brain.BrainIndexClient;
import com.proovy.global.infra.brain.BrainIndexWire;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Note Asset PDF 색인 job 등록·조회·취소 및 Brain 멱등 revoke 전달 조정 서비스.
 */
@Slf4j
@Service
public class AssetIndexCoordinationService {

    private final AssetIndexJobStore jobStore;
    private final AssetIndexRevokeOutboxStore revokeOutboxStore;
    private final AssetIndexProperties properties;
    private final ObjectProvider<BrainIndexClient> brainIndexClientProvider;
    private final String revokeOwner = "revoke-" + UUID.randomUUID().toString().substring(0, 8);

    public AssetIndexCoordinationService(
            AssetIndexJobStore jobStore,
            AssetIndexRevokeOutboxStore revokeOutboxStore,
            AssetIndexProperties properties,
            ObjectProvider<BrainIndexClient> brainIndexClientProvider) {
        this.jobStore = Objects.requireNonNull(jobStore, "jobStore");
        this.revokeOutboxStore = Objects.requireNonNull(revokeOutboxStore, "revokeOutboxStore");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.brainIndexClientProvider = Objects.requireNonNull(brainIndexClientProvider, "brainIndexClientProvider");
    }

    public String extractionVersion() {
        return properties.extractionVersion();
    }

    /**
     * 확정된 {@code NOTE_ASSET} PDF에 대해 현재 트랜잭션 안에서 영속 색인 job을 등록하고
     * 즉시 노출할 색인 상태를 반환한다. {@code TURN_ATTACHMENT}와 이미지는 job을 만들지 않고 {@code null}을 반환한다.
     */
    public AssetIndexStatusView enqueueOnConfirmInCurrentTx(Asset asset) {
        if (!AssetIndexStatusView.isIndexableNotePdf(asset)) {
            return null;
        }
        Optional<UUID> created = jobStore.enqueueIfNoteAssetPdf(
                asset, properties.extractionVersion(), properties.maxBatchRetries());
        if (created.isPresent()) {
            log.info("[AssetIndex] 색인 job 등록 - jobId: {}, assetId: {}, noteId: {}, totalPages: {}",
                    created.get(), asset.getId(), asset.getNoteId(), asset.getPageCount());
            return new AssetIndexStatusView(NoteAssetIndexStatus.INDEXING, 0, asset.getPageCount());
        }
        return getStatusForAsset(asset);
    }

    public AssetIndexStatusView getStatusForAsset(Asset asset) {
        if (!AssetIndexStatusView.isIndexableNotePdf(asset)) {
            return null;
        }
        AssetIndexStatusView fromJob = asset.getId() != null
                ? jobStore.findLatestStatusForAsset(asset.getId(), properties.extractionVersion()).orElse(null)
                : null;
        return AssetIndexStatusView.resolveForAsset(asset, fromJob);
    }

    public Map<Long, AssetIndexStatusView> getStatusesForAssets(Collection<Asset> assets) {
        if (assets == null || assets.isEmpty()) {
            return Map.of();
        }
        List<Asset> pdfAssets = assets.stream()
                .filter(AssetIndexStatusView::isIndexableNotePdf)
                .filter(a -> a.getId() != null)
                .toList();
        if (pdfAssets.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = pdfAssets.stream().map(Asset::getId).distinct().toList();
        Map<Long, AssetIndexStatusView> fromJobs = jobStore.findLatestStatusesForAssets(
                ids, properties.extractionVersion());
        Map<Long, AssetIndexStatusView> resolved = new LinkedHashMap<>();
        for (Asset asset : pdfAssets) {
            resolved.put(asset.getId(), AssetIndexStatusView.resolveForAsset(asset, fromJobs.get(asset.getId())));
        }
        return resolved;
    }

    /**
     * 자산/노트 삭제 트랜잭션 안에서 진행 중인 색인 job을 즉시 취소하고 영속 revoke outbox를 적재한다.
     * 트랜잭션 커밋 후 즉시 Brain {@code POST /internal/v1/index/revoke} 호출을 시도하며,
     * 실패 시 outbox 재시도 경로가 멱등 전달을 보장한다.
     */
    public void cancelAndScheduleRevokeInCurrentTx(Collection<Asset> assets, String reason) {
        if (assets == null || assets.isEmpty()) {
            return;
        }
        List<Asset> pdfAssets = assets.stream()
                .filter(AssetIndexStatusView::isIndexableNotePdf)
                .filter(a -> a.getId() != null && a.getNoteId() != null)
                .toList();
        if (pdfAssets.isEmpty()) {
            return;
        }
        List<Long> assetIds = pdfAssets.stream().map(Asset::getId).distinct().toList();
        int canceled = jobStore.cancelActiveJobsForAssets(assetIds);
        List<Long> outboxIds = new ArrayList<>(pdfAssets.size());
        for (Asset asset : pdfAssets) {
            long outboxId = revokeOutboxStore.enqueueInCurrentTx(asset.getNoteId(), asset.getId(), null, reason);
            if (outboxId > 0) {
                outboxIds.add(outboxId);
            }
        }
        log.info("[AssetIndex] 삭제에 따른 색인 job 취소 및 revoke outbox 적재 - assetCount: {}, canceledJobs: {}, outboxCount: {}",
                assetIds.size(), canceled, outboxIds.size());

        if (outboxIds.isEmpty()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchClaimedRevokeIds(outboxIds);
                }
            });
        } else {
            dispatchClaimedRevokeIds(outboxIds);
        }
    }

    /** 만기된 PENDING revoke outbox 항목을 SKIP LOCKED 선점 후 재전송한다. */
    public int drainDueRevokes(int batchLimit) {
        if (brainIndexClientProvider.getIfAvailable() == null) {
            return 0;
        }
        List<AssetIndexRevokeOutboxStore.RevokeOutboxEntry> claimed =
                revokeOutboxStore.claimDuePending(revokeOwner, properties.revokeLeaseTtl(), batchLimit);
        return dispatchRevokeEntries(claimed);
    }

    /** 운영 복구: 영구 오류로 FAILED에 머문 revoke outbox 항목을 다시 PENDING으로 되돌린다. */
    public int requeueFailedRevokes() {
        return revokeOutboxStore.requeueAllFailed();
    }

    private void dispatchClaimedRevokeIds(List<Long> outboxIds) {
        if (brainIndexClientProvider.getIfAvailable() == null) {
            log.debug("[AssetIndex] BrainIndexClient 미설정으로 revoke outbox 전달 보류 - count: {}", outboxIds.size());
            return;
        }
        List<AssetIndexRevokeOutboxStore.RevokeOutboxEntry> claimed =
                revokeOutboxStore.claimPendingByIds(outboxIds, revokeOwner, properties.revokeLeaseTtl());
        dispatchRevokeEntries(claimed);
    }

    int dispatchRevokeEntries(List<AssetIndexRevokeOutboxStore.RevokeOutboxEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        BrainIndexClient client = brainIndexClientProvider.getIfAvailable();
        if (client == null) {
            return 0;
        }
        int completed = 0;
        for (AssetIndexRevokeOutboxStore.RevokeOutboxEntry entry : entries) {
            String owner = entry.leaseOwner() != null ? entry.leaseOwner() : revokeOwner;
            BrainIndexWire.RevokeRequest request = new BrainIndexWire.RevokeRequest(
                    BrainIndexWire.CONTRACT_VERSION,
                    String.valueOf(entry.noteId()),
                    String.valueOf(entry.assetId()),
                    entry.jobId() != null ? entry.jobId().toString() : null,
                    entry.reason());
            try {
                BrainIndexWire.RevokeResponse response = client.revoke(request);
                revokeOutboxStore.markCompleted(entry.id(), owner);
                completed++;
                log.info("[AssetIndex] Brain revoke 완료 - outboxId: {}, noteId: {}, assetId: {}, alreadyRevoked: {}, purgedPages: {}",
                        entry.id(), entry.noteId(), entry.assetId(),
                        response.alreadyRevoked(), response.purgedPages());
            } catch (BrainIndexCallException e) {
                Duration backoff = computeBackoff(
                        properties.revokeRetryBackoff(), entry.attemptCount(), properties.revokeMaxBackoff());
                if (e.isRetryable()) {
                    // 일시적 장애는 FAILED로 고착시키지 않고 상한 백오프로 영구 재시도 가능(PENDING) 유지
                    revokeOutboxStore.recordTransientFailure(entry.id(), owner, e.safeErrorCode(), backoff);
                    log.warn("[AssetIndex] Brain revoke 일시 실패 (PENDING 재시도 유지) - outboxId: {}, assetId: {}, attempt: {}, error: {}",
                            entry.id(), entry.assetId(), entry.attemptCount() + 1, e.safeErrorCode());
                } else {
                    revokeOutboxStore.recordPermanentFailure(
                            entry.id(), owner, e.safeErrorCode(), backoff, properties.revokeMaxAttempts());
                    log.warn("[AssetIndex] Brain revoke 비재시도 오류 - outboxId: {}, assetId: {}, attempt: {}, error: {}",
                            entry.id(), entry.assetId(), entry.attemptCount() + 1, e.safeErrorCode());
                }
            } catch (RuntimeException e) {
                Duration backoff = computeBackoff(
                        properties.revokeRetryBackoff(), entry.attemptCount(), properties.revokeMaxBackoff());
                revokeOutboxStore.recordTransientFailure(entry.id(), owner, "UNEXPECTED_ERROR", backoff);
                log.warn("[AssetIndex] Brain revoke 예기치 못한 오류 (PENDING 재시도 유지) - outboxId: {}, assetId: {}",
                        entry.id(), entry.assetId());
            }
        }
        return completed;
    }

    static Duration computeBackoff(Duration base, int attemptCount) {
        return computeBackoff(base, attemptCount, Duration.ofSeconds(60));
    }

    static Duration computeBackoff(Duration base, int attemptCount, Duration maxCap) {
        long shift = Math.min(8, Math.max(0, attemptCount));
        long capMillis = Math.max(base.toMillis(), maxCap.toMillis());
        long millis = Math.min(capMillis, base.toMillis() * (1L << shift));
        return Duration.ofMillis(Math.max(100L, millis));
    }
}
