package com.proovy.domain.asset.index;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.run.brain.NoteAssetIndexStatus;
import com.proovy.global.infra.brain.BrainIndexCallException;
import com.proovy.global.infra.brain.BrainIndexClient;
import com.proovy.global.infra.brain.BrainIndexWire;
import com.proovy.global.maintenance.DbDeadlineSupport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Note Asset PDF 색인 job 등록·조회·취소 및 Brain 멱등 revoke 전달 조정 서비스.
 * <p>
 * <ul>
 *   <li>모든 revoke outbox 선점(claim)은 호출마다 고유 UUID 토큰({@code revoke-<uuid>})을 발급해
 *       동일 인스턴스 내 재선점에서도 만료된 지연 결과가 활성 선점을 덮어쓰지 못하게 펜싱한다.</li>
 *   <li>삭제 요청의 post-commit 즉시 전달은 호출 스레드/트랜잭션 경계 밖의 격리된 유한 스레드 풀로 위임해
 *       DELETE 응답 지연 및 커넥션 점유를 방지한다. 큐가 가득 차면 영속 outbox 스케줄러가 회수한다.</li>
 * </ul>
 */
@Slf4j
@Service
public class AssetIndexCoordinationService implements DisposableBean {

    /** 단일 lease(기본 45s) 안에서 직렬 전달 가능한 최대 건수(3 × 10s requestTimeout < 45s). */
    static final int MAX_CLAIM_BATCH_SIZE = 3;

    private final AssetIndexJobStore jobStore;
    private final AssetIndexRevokeOutboxStore revokeOutboxStore;
    private final AssetIndexProperties properties;
    private final ObjectProvider<BrainIndexClient> brainIndexClientProvider;
    private final ExecutorService revokeDispatchExecutor;

    public AssetIndexCoordinationService(
            AssetIndexJobStore jobStore,
            AssetIndexRevokeOutboxStore revokeOutboxStore,
            AssetIndexProperties properties,
            ObjectProvider<BrainIndexClient> brainIndexClientProvider) {
        this.jobStore = Objects.requireNonNull(jobStore, "jobStore");
        this.revokeOutboxStore = Objects.requireNonNull(revokeOutboxStore, "revokeOutboxStore");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.brainIndexClientProvider = Objects.requireNonNull(brainIndexClientProvider, "brainIndexClientProvider");
        AtomicInteger seq = new AtomicInteger(1);
        this.revokeDispatchExecutor = new ThreadPoolExecutor(
                1,
                2,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "asset-index-revoke-dispatch-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public void destroy() {
        revokeDispatchExecutor.shutdownNow();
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
     * 커밋 직후에는 삭제 요청 스레드/트랜잭션 자원을 잡지 않고 격리된 유한 비동기 풀에서 1차 전달을 예약한다.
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
        List<Long> immutableIds = List.copyOf(outboxIds);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    scheduleAsyncRevokeDispatch(immutableIds);
                }
            });
        } else {
            scheduleAsyncRevokeDispatch(immutableIds);
        }
    }

    private void scheduleAsyncRevokeDispatch(List<Long> outboxIds) {
        if (brainIndexClientProvider.getIfAvailable() == null) {
            return;
        }
        try {
            revokeDispatchExecutor.execute(() -> dispatchClaimedRevokeIdsSafely(outboxIds));
        } catch (RejectedExecutionException e) {
            // 유한 큐가 가득 찬 경우 영속 PENDING 행은 revoke 복구 스케줄러가 안전하게 회수한다.
            log.debug("[AssetIndex] revoke 즉시 전달 큐 포화; 복구 스케줄러로 이월 - count: {}", outboxIds.size());
        }
    }

    private void dispatchClaimedRevokeIdsSafely(List<Long> outboxIds) {
        try {
            for (int offset = 0; offset < outboxIds.size(); offset += MAX_CLAIM_BATCH_SIZE) {
                List<Long> slice = outboxIds.subList(offset, Math.min(outboxIds.size(), offset + MAX_CLAIM_BATCH_SIZE));
                String claimToken = newClaimToken();
                List<AssetIndexRevokeOutboxStore.RevokeOutboxEntry> claimed =
                        revokeOutboxStore.claimPendingByIds(slice, claimToken, properties.revokeLeaseTtl());
                dispatchRevokeEntries(claimed);
            }
        } catch (RuntimeException e) {
            log.warn("[AssetIndex] 비동기 revoke 즉시 전달 중 오류(복구 스케줄러가 재시도): {}", e.getMessage());
        }
    }

    public record BoundedRevokeDrainResult(int completed, boolean deferred) {
    }

    /** 만기된 PENDING revoke outbox 항목을 유한 청크 + 호출별 고유 토큰으로 선점 후 재전송한다. */
    public int drainDueRevokes(int batchLimit) {
        if (brainIndexClientProvider.getIfAvailable() == null || batchLimit <= 0) {
            return 0;
        }
        int totalCompleted = 0;
        int remaining = batchLimit;
        while (remaining > 0) {
            int chunk = Math.min(remaining, MAX_CLAIM_BATCH_SIZE);
            String claimToken = newClaimToken();
            List<AssetIndexRevokeOutboxStore.RevokeOutboxEntry> claimed =
                    revokeOutboxStore.claimDuePending(claimToken, properties.revokeLeaseTtl(), chunk);
            if (claimed.isEmpty()) {
                break;
            }
            totalCompleted += dispatchRevokeEntries(claimed);
            remaining -= claimed.size();
            if (claimed.size() < chunk) {
                break;
            }
        }
        return totalCompleted;
    }

    /**
     * 유지보수 Job 등 유한 예산 호출자용: 만기 PENDING revoke outbox 항목을
     * {@code batchLimit}와 절대 시간 예산({@code timeBudgetMs}) 내에서 선점·전달한다.
     * 예산이 소진되면 미처리 선점 행의 lease를 반납하고 {@code deferred=true}를 반환한다.
     */
    public BoundedRevokeDrainResult drainDueRevokesBounded(
            int batchLimit, long timeBudgetMs, LongSupplier nanoTimeSupplier) {
        if (brainIndexClientProvider.getIfAvailable() == null || batchLimit <= 0) {
            return new BoundedRevokeDrainResult(0, false);
        }
        LongSupplier clock = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
        long totalBudgetMs = Math.max(1L, timeBudgetMs);
        long deadlineNanos = clock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(totalBudgetMs);
        long commitReserveNanos = TimeUnit.MILLISECONDS.toNanos(
                Math.min(2_000L, Math.max(0L, totalBudgetMs / 5L)));

        int totalCompleted = 0;
        int remaining = batchLimit;
        boolean deferred = false;
        try {
            while (remaining > 0) {
                if (deadlineNanos - clock.getAsLong() <= commitReserveNanos) {
                    deferred = hasDuePendingSafely(deadlineNanos, clock);
                    break;
                }
                int chunk = Math.min(remaining, MAX_CLAIM_BATCH_SIZE);
                String claimToken = newClaimToken();
                List<AssetIndexRevokeOutboxStore.RevokeOutboxEntry> claimed =
                        revokeOutboxStore.claimDuePending(
                                claimToken, properties.revokeLeaseTtl(), chunk, deadlineNanos, clock);
                if (claimed.isEmpty()) {
                    break;
                }
                BoundedRevokeDrainResult chunkRes = dispatchRevokeEntriesBounded(
                        claimed, deadlineNanos, commitReserveNanos, clock);
                totalCompleted += chunkRes.completed();
                remaining -= claimed.size();
                if (chunkRes.deferred()) {
                    deferred = true;
                    break;
                }
                if (claimed.size() < chunk) {
                    break;
                }
            }
            if (!deferred && remaining <= 0 && hasDuePendingSafely(deadlineNanos, clock)) {
                deferred = true;
            }
        } catch (RuntimeException failure) {
            if (!DbDeadlineSupport.isBudgetExhaustion(failure, deadlineNanos, clock)) {
                throw failure;
            }
            deferred = true;
        }
        return new BoundedRevokeDrainResult(totalCompleted, deferred);
    }

    private boolean hasDuePendingSafely(long deadlineNanos, LongSupplier clock) {
        if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
            return true;
        }
        try {
            return revokeOutboxStore.hasDuePending(deadlineNanos, clock);
        } catch (RuntimeException failure) {
            if (DbDeadlineSupport.isBudgetExhaustion(failure, deadlineNanos, clock)) {
                return true;
            }
            throw failure;
        }
    }

    /** 운영 복구: 영구 오류로 FAILED에 머문 revoke outbox 항목을 다시 PENDING으로 되돌린다. */
    public int requeueFailedRevokes() {
        return revokeOutboxStore.requeueAllFailed();
    }

    int dispatchRevokeEntries(List<AssetIndexRevokeOutboxStore.RevokeOutboxEntry> entries) {
        return dispatchRevokeEntriesBounded(entries, Long.MAX_VALUE, 0L, null).completed();
    }

    BoundedRevokeDrainResult dispatchRevokeEntriesBounded(
            List<AssetIndexRevokeOutboxStore.RevokeOutboxEntry> entries,
            long deadlineNanos,
            long commitReserveNanos,
            LongSupplier clock) {
        if (entries == null || entries.isEmpty()) {
            return new BoundedRevokeDrainResult(0, false);
        }
        BrainIndexClient client = brainIndexClientProvider.getIfAvailable();
        if (client == null) {
            return new BoundedRevokeDrainResult(0, false);
        }
        boolean bounded = DbDeadlineSupport.isBounded(deadlineNanos);
        int completed = 0;
        boolean deferred = false;
        for (int i = 0; i < entries.size(); i++) {
            AssetIndexRevokeOutboxStore.RevokeOutboxEntry entry = entries.get(i);
            String claimToken = entry.leaseOwner();
            if (claimToken == null || claimToken.isBlank()) {
                continue;
            }
            Duration timeoutOverride = null;
            if (bounded && clock != null) {
                long remainingWorkNanos = (deadlineNanos - commitReserveNanos) - clock.getAsLong();
                if (remainingWorkNanos <= 0L) {
                    List<Long> unprocessedIds = entries.subList(i, entries.size()).stream()
                            .filter(e -> claimToken.equals(e.leaseOwner()))
                            .map(AssetIndexRevokeOutboxStore.RevokeOutboxEntry::id)
                            .toList();
                    releaseRevokeLeasesSafely(unprocessedIds, claimToken, deadlineNanos, clock);
                    deferred = true;
                    break;
                }
                timeoutOverride = Duration.ofNanos(Math.max(1_000_000L, remainingWorkNanos));
            }
            BrainIndexWire.RevokeRequest request = new BrainIndexWire.RevokeRequest(
                    BrainIndexWire.CONTRACT_VERSION,
                    String.valueOf(entry.noteId()),
                    String.valueOf(entry.assetId()),
                    entry.jobId() != null ? entry.jobId().toString() : null,
                    entry.reason());
            try {
                BrainIndexWire.RevokeResponse response = timeoutOverride != null
                        ? client.revoke(request, timeoutOverride)
                        : client.revoke(request);
                boolean marked = revokeOutboxStore.markCompleted(entry.id(), claimToken, deadlineNanos, clock);
                if (marked) {
                    completed++;
                    log.info("[AssetIndex] Brain revoke 완료 - outboxId: {}, noteId: {}, assetId: {}, alreadyRevoked: {}, purgedPages: {}",
                            entry.id(), entry.noteId(), entry.assetId(),
                            response.alreadyRevoked(), response.purgedPages());
                } else {
                    log.info("[AssetIndex] Brain revoke 완료 반영 생략(선점 토큰 만료/재선점됨) - outboxId: {}, assetId: {}",
                            entry.id(), entry.assetId());
                }
            } catch (BrainIndexCallException e) {
                if (bounded
                        && clock != null
                        && e.kind() == BrainIndexCallException.Kind.TIMEOUT
                        && (clock.getAsLong() >= (deadlineNanos - commitReserveNanos)
                            || (timeoutOverride != null && timeoutOverride.compareTo(Duration.ofSeconds(25)) < 0))) {
                    List<Long> unprocessedIds = entries.subList(i, entries.size()).stream()
                            .filter(it -> claimToken.equals(it.leaseOwner()))
                            .map(AssetIndexRevokeOutboxStore.RevokeOutboxEntry::id)
                            .toList();
                    releaseRevokeLeasesSafely(unprocessedIds, claimToken, deadlineNanos, clock);
                    log.info("[AssetIndex] 유지보수 revoke 예산 마감으로 원격 오류 기록 없이 이월 - outboxId: {}, remaining: {}",
                            entry.id(), unprocessedIds.size());
                    deferred = true;
                    break;
                }
                Duration backoff = computeBackoff(
                        properties.revokeRetryBackoff(), entry.attemptCount(), properties.revokeMaxBackoff());
                if (e.isRetryable()) {
                    boolean recorded = revokeOutboxStore.recordTransientFailure(
                            entry.id(), claimToken, e.safeErrorCode(), backoff, deadlineNanos, clock);
                    if (recorded) {
                        log.warn("[AssetIndex] Brain revoke 일시 실패 (PENDING 재시도 유지) - outboxId: {}, assetId: {}, attempt: {}, error: {}",
                                entry.id(), entry.assetId(), entry.attemptCount() + 1, e.safeErrorCode());
                    } else {
                        log.info("[AssetIndex] Brain revoke 일시 실패 반영 생략(선점 토큰 만료/재선점됨) - outboxId: {}", entry.id());
                    }
                } else {
                    boolean recorded = revokeOutboxStore.recordPermanentFailure(
                            entry.id(), claimToken, e.safeErrorCode(), backoff, properties.revokeMaxAttempts(),
                            deadlineNanos, clock);
                    if (recorded) {
                        log.warn("[AssetIndex] Brain revoke 비재시도 오류 - outboxId: {}, assetId: {}, attempt: {}, error: {}",
                                entry.id(), entry.assetId(), entry.attemptCount() + 1, e.safeErrorCode());
                    } else {
                        log.info("[AssetIndex] Brain revoke 비재시도 오류 반영 생략(선점 토큰 만료/재선점됨) - outboxId: {}", entry.id());
                    }
                }
            } catch (RuntimeException e) {
                if (bounded && DbDeadlineSupport.isBudgetExhaustion(e, deadlineNanos, clock)) {
                    deferred = true;
                    break;
                }
                Duration backoff = computeBackoff(
                        properties.revokeRetryBackoff(), entry.attemptCount(), properties.revokeMaxBackoff());
                revokeOutboxStore.recordTransientFailure(
                        entry.id(), claimToken, "UNEXPECTED_ERROR", backoff, deadlineNanos, clock);
                log.warn("[AssetIndex] Brain revoke 예기치 못한 오류 (PENDING 재시도 유지) - outboxId: {}, assetId: {}",
                        entry.id(), entry.assetId());
            }
        }
        return new BoundedRevokeDrainResult(completed, deferred);
    }

    private void releaseRevokeLeasesSafely(
            List<Long> ids, String claimToken, long deadlineNanos, LongSupplier clock) {
        try {
            revokeOutboxStore.releaseLeases(ids, claimToken, deadlineNanos, clock);
        } catch (RuntimeException failure) {
            if (!DbDeadlineSupport.isBudgetExhaustion(failure, deadlineNanos, clock)) {
                throw failure;
            }
        }
    }

    static String newClaimToken() {
        return "revoke-" + UUID.randomUUID();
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
