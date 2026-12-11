package com.proovy.domain.asset.index;

import com.proovy.global.infra.brain.BrainIndexCallException;
import com.proovy.global.infra.brain.BrainIndexClient;
import com.proovy.global.infra.brain.BrainIndexWire;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;

/**
 * Note Asset PDF 전용 색인 워커 및 revoke outbox 복구 루프.
 * <p>
 * 풀이 실행 슬롯({@code RunCoordinator})과 완전히 분리된 스레드 풀·세마포어·lease·fence 소유권으로
 * {@code asset_index_jobs}를 페이지 조각(bounded batch) 단위로 처리한다.
 * <ul>
 *   <li>{@code BrainIndexClient}가 구성돼 있으면 {@code workerEnabled=false}여도 revoke outbox 복구 루프는
 *       항상 기동해 삭제된 자산의 Brain tombstone 전달을 보장한다.</li>
 *   <li>배치 호출 중에는 {@code leaseTtl / 3} 주기로 lease를 갱신해 장시간 스캔 배치 중 조기 takeover를 막는다.</li>
 *   <li>grant 발급 예외는 fenced retry 경로({@code GRANT_ISSUANCE_FAILED})로 흡수해 무한 재시도·고착을 막는다.</li>
 * </ul>
 */
@Slf4j
public class AssetIndexWorker implements SmartLifecycle {

    private final AssetIndexJobStore jobStore;
    private final AssetIndexGrantProvider grantProvider;
    private final AssetIndexCoordinationService coordinationService;
    private final ObjectProvider<BrainIndexClient> brainIndexClientProvider;
    private final AssetIndexProperties properties;
    private final String workerOwner;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean batchPollingActive = new AtomicBoolean(false);
    private final AtomicBoolean revokeRecoveryActive = new AtomicBoolean(false);
    private final Semaphore slots;
    private volatile ScheduledExecutorService batchScheduler;
    private volatile ScheduledExecutorService revokeScheduler;
    private volatile ScheduledExecutorService heartbeatScheduler;
    private volatile ExecutorService executor;

    public AssetIndexWorker(
            AssetIndexJobStore jobStore,
            AssetIndexGrantProvider grantProvider,
            AssetIndexCoordinationService coordinationService,
            ObjectProvider<BrainIndexClient> brainIndexClientProvider,
            AssetIndexProperties properties) {
        this(jobStore, grantProvider, coordinationService, brainIndexClientProvider, properties,
                "idx-worker-" + UUID.randomUUID().toString().substring(0, 8));
    }

    public AssetIndexWorker(
            AssetIndexJobStore jobStore,
            AssetIndexGrantProvider grantProvider,
            AssetIndexCoordinationService coordinationService,
            ObjectProvider<BrainIndexClient> brainIndexClientProvider,
            AssetIndexProperties properties,
            String workerOwner) {
        this.jobStore = Objects.requireNonNull(jobStore, "jobStore");
        this.grantProvider = Objects.requireNonNull(grantProvider, "grantProvider");
        this.coordinationService = Objects.requireNonNull(coordinationService, "coordinationService");
        this.brainIndexClientProvider = Objects.requireNonNull(brainIndexClientProvider, "brainIndexClientProvider");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.workerOwner = Objects.requireNonNull(workerOwner, "workerOwner");
        this.slots = new Semaphore(properties.maxConcurrentJobs());
    }

    public String workerOwner() {
        return workerOwner;
    }

    public boolean isBatchPollingActive() {
        return batchPollingActive.get();
    }

    public boolean isRevokeRecoveryActive() {
        return revokeRecoveryActive.get();
    }

    @Override
    public void start() {
        if (brainIndexClientProvider.getIfAvailable() == null) {
            log.info("[AssetIndexWorker] BrainIndexClient 미구성; 색인 워커 및 revoke 복구 루프를 시작하지 않습니다.");
            return;
        }
        if (!properties.revokeRecoveryEnabled() && !properties.workerEnabled()) {
            log.info("[AssetIndexWorker] proovy.index.worker-enabled=false, revoke-recovery-enabled=false; 백그라운드 폴러를 시작하지 않습니다. owner={}",
                    workerOwner);
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }

        // 1. Revoke outbox 복구 루프는 revokeRecoveryEnabled=true일 때만 기동한다(유지보수 Job에서는 명시 단계가 소유).
        if (properties.revokeRecoveryEnabled()) {
            long revokeMs = properties.revokePollInterval().toMillis();
            this.revokeScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "asset-index-revoke-scheduler");
                t.setDaemon(true);
                return t;
            });
            revokeScheduler.scheduleWithFixedDelay(this::drainRevokesSafely, 0L, revokeMs, TimeUnit.MILLISECONDS);
            revokeRecoveryActive.set(true);
        }

        // 2. 배치 색인 워커는 workerEnabled=true일 때만 시작한다.
        if (!properties.workerEnabled()) {
            log.info("[AssetIndexWorker] proovy.index.worker-enabled=false; revoke 복구 루프만 활성화했습니다. owner={}",
                    workerOwner);
            return;
        }

        AtomicInteger workerSeq = new AtomicInteger(1);
        this.executor = Executors.newFixedThreadPool(properties.maxConcurrentJobs(), r -> {
            Thread t = new Thread(r, "asset-index-worker-" + workerSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "asset-index-heartbeat");
            t.setDaemon(true);
            return t;
        });
        this.batchScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "asset-index-scheduler");
            t.setDaemon(true);
            return t;
        });
        long pollMs = properties.pollInterval().toMillis();
        batchScheduler.scheduleWithFixedDelay(this::pollAndDispatch, 0L, pollMs, TimeUnit.MILLISECONDS);
        batchPollingActive.set(true);
        log.info("[AssetIndexWorker] 시작됨 - owner: {}, maxConcurrentJobs: {}, textBatch: {}, scanBatch: {}, leaseTtl: {}, batchTimeout: {}",
                workerOwner, properties.maxConcurrentJobs(), properties.textBatchSize(), properties.scanBatchSize(),
                properties.leaseTtl(), properties.batchTimeout());
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        batchPollingActive.set(false);
        revokeRecoveryActive.set(false);
        shutdownNowSafely(batchScheduler);
        shutdownNowSafely(revokeScheduler);
        shutdownNowSafely(heartbeatScheduler);
        ExecutorService exec = this.executor;
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(5, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exec.shutdownNow();
            }
        }
        log.info("[AssetIndexWorker] 중지됨 - owner: {}", workerOwner);
    }

    private static void shutdownNowSafely(ScheduledExecutorService service) {
        if (service != null) {
            service.shutdownNow();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 10;
    }

    private void pollAndDispatch() {
        if (!running.get() || !batchPollingActive.get()) {
            return;
        }
        while (running.get() && batchPollingActive.get() && slots.tryAcquire()) {
            boolean dispatched = false;
            try {
                Optional<AssetIndexJob> claimed = claimNext();
                if (claimed.isEmpty()) {
                    return;
                }
                AssetIndexJob job = claimed.get();
                executor.submit(() -> {
                    try {
                        processClaimedJob(job);
                    } finally {
                        slots.release();
                    }
                });
                dispatched = true;
            } catch (RuntimeException e) {
                log.warn("[AssetIndexWorker] claim 중 오류 - owner: {}, error: {}", workerOwner, e.getMessage());
                return;
            } finally {
                if (!dispatched) {
                    slots.release();
                }
            }
        }
    }

    private void drainRevokesSafely() {
        if (!running.get()) {
            return;
        }
        try {
            coordinationService.drainDueRevokes(20);
        } catch (RuntimeException e) {
            log.warn("[AssetIndexWorker] revoke outbox 재전송 중 오류: {}", e.getMessage());
        }
    }

    /** 실행 가능한 다음 job(PENDING 또는 lease 만료 RUNNING) 하나를 펜싱 claim한다. */
    public Optional<AssetIndexJob> claimNext() {
        String fenceToken = UUID.randomUUID().toString();
        return jobStore.claimNext(workerOwner, fenceToken, properties.leaseTtl());
    }

    /** 테스트·수동 구동용: 다음 가용 job 하나를 현재 스레드에서 끝까지(또는 retry/cancel까지) 처리한다. */
    public boolean processNextAvailableJob() {
        Optional<AssetIndexJob> claimed = claimNext();
        if (claimed.isEmpty()) {
            return false;
        }
        processClaimedJob(claimed.get());
        return true;
    }

    /**
     * claim된 job을 끝까지(완료·재시도 예약·취소·펜스 상실) 배치 단위로 실행한다.
     * 첫 미확인 배치는 2.24 배치 예산 계약에 따라 scan slice(기본 5쪽) 이하로 시작하고,
     * 텍스트 레이어임이 확인된 이후에만 textBatchSize(기본 20쪽)로 가속한다.
     */
    public void processClaimedJob(AssetIndexJob claimed) {
        AssetIndexJob current = claimed;
        int batchSize = Math.min(properties.scanBatchSize(), properties.textBatchSize());
        while (current != null && current.nextPage() <= current.totalPages()) {
            BatchStepResult step = executeSingleBatch(current, batchSize);
            if (step.nextJob() == null) {
                return;
            }
            current = step.nextJob();
            batchSize = step.nextBatchSize();
        }
    }

    public record BatchStepResult(AssetIndexJob nextJob, int nextBatchSize, boolean fencedOut) {
    }

    public record BoundedIndexDrainResult(int batchesProcessed, int jobsClaimed, boolean deferred) {
    }

    /**
     * 유지보수 Job 등 유한 예산 호출자용: 만기된 PENDING/stale RUNNING 색인 job을
     * {@code maxBatches}와 절대 시간 예산({@code timeBudgetMs}) 내에서 펜싱 처리한다.
     * 예산 또는 배치 상한에 도달해 작업이 남으면 현재 lease를 펜스 검증 아래 반납(PENDING)해
     * 다음 유지보수 실행이나 기동된 서비스 워커가 즉시 이어받을 수 있게 한다.
     */
    public BoundedIndexDrainResult drainDueIndexBatchesBounded(
            int maxBatches, long timeBudgetMs, LongSupplier nanoTimeSupplier) {
        if (brainIndexClientProvider.getIfAvailable() == null || maxBatches <= 0) {
            return new BoundedIndexDrainResult(0, 0, false);
        }
        LongSupplier clock = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
        long deadlineNanos = clock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeBudgetMs));

        int batchesProcessed = 0;
        int jobsClaimed = 0;
        boolean deferred = false;

        while (batchesProcessed < maxBatches) {
            if (clock.getAsLong() >= deadlineNanos) {
                deferred = true;
                break;
            }
            Optional<AssetIndexJob> claimedOpt = claimNext();
            if (claimedOpt.isEmpty()) {
                break;
            }
            jobsClaimed++;
            AssetIndexJob current = claimedOpt.get();
            int batchSize = Math.min(properties.scanBatchSize(), properties.textBatchSize());

            while (current != null && current.nextPage() <= current.totalPages() && batchesProcessed < maxBatches) {
                long remainingNanos = deadlineNanos - clock.getAsLong();
                if (remainingNanos <= 0L) {
                    deferred = true;
                    break;
                }
                Duration timeoutOverride = Duration.ofNanos(Math.max(1_000_000L, remainingNanos));
                BatchStepResult step = executeSingleBatch(current, batchSize, timeoutOverride);
                batchesProcessed++;
                if (step.nextJob() == null) {
                    current = null;
                    break;
                }
                current = step.nextJob();
                batchSize = step.nextBatchSize();
            }

            if (current != null && current.nextPage() <= current.totalPages()) {
                jobStore.releaseLeaseForContinuation(current.jobId(), current.fenceToken(), current.leaseOwner());
                deferred = true;
                break;
            }
        }

        if (!deferred && batchesProcessed >= maxBatches && jobStore.hasClaimableWork()) {
            deferred = true;
        }
        return new BoundedIndexDrainResult(batchesProcessed, jobsClaimed, deferred);
    }

    /**
     * claim된 job의 현재 cursor({@code nextPage})에서 정확히 한 배치만 실행하고 DB 상태를 갱신한다.
     * 배치 실행 중에는 lease heartbeat를 주기적으로 갱신해 장시간 스캔 배치의 조기 takeover를 막는다.
     */
    public BatchStepResult executeSingleBatch(AssetIndexJob current, int requestedBatchSize) {
        return executeSingleBatch(current, requestedBatchSize, null);
    }

    public BatchStepResult executeSingleBatch(
            AssetIndexJob current, int requestedBatchSize, Duration callTimeoutOverride) {
        BrainIndexClient client = brainIndexClientProvider.getIfAvailable();
        if (client == null) {
            log.warn("[AssetIndexWorker] BrainIndexClient 없음 - jobId: {}", current.jobId());
            return new BatchStepResult(null, requestedBatchSize, false);
        }
        int effectiveBatchSize = Math.max(1, Math.min(BrainIndexWire.MAX_BATCH_PAGES, requestedBatchSize));

        // 1. 자산 ACTIVE + job RUNNING/유효 lease 확인 후 job 전용 단기 서명 URL 발급.
        //    - LeaseLost(만료/재선점): DB를 건드리지 않고 fenced-out 종료(takeover 보존).
        //    - AssetUnavailable(유효 lease 아래 자산/노트 삭제): job 취소.
        //    - 발급 예외(GCS 서명/스토리지 장애): fenced retry로 흡수해 무한 RUNNING 고착 차단.
        AssetIndexGrantProvider.GrantOutcome grantOutcome;
        try {
            grantOutcome = grantProvider.resolveGrantFor(current);
        } catch (RuntimeException e) {
            Duration backoff = AssetIndexCoordinationService.computeBackoff(
                    properties.retryBackoff(), current.batchRetryCount());
            jobStore.recordRetryableFailure(
                    current.jobId(), current.fenceToken(), current.leaseOwner(), "GRANT_ISSUANCE_FAILED", backoff);
            log.warn("[AssetIndexWorker] job grant 발급 실패로 백오프 재시도 예약 - jobId: {}, assetId: {}, retry: {}",
                    current.jobId(), current.assetId(), current.batchRetryCount() + 1);
            return new BatchStepResult(null, effectiveBatchSize, false);
        }
        if (grantOutcome instanceof AssetIndexGrantProvider.GrantOutcome.LeaseLost) {
            log.info("[AssetIndexWorker] lease 만료 또는 펜스 상실로 배치 실행 중단(takeover 보존) - jobId: {}, assetId: {}",
                    current.jobId(), current.assetId());
            return new BatchStepResult(null, effectiveBatchSize, true);
        }
        if (grantOutcome instanceof AssetIndexGrantProvider.GrantOutcome.AssetUnavailable) {
            jobStore.markCanceledIfOwned(
                    current.jobId(), current.fenceToken(), current.leaseOwner(), "asset_unavailable");
            log.info("[AssetIndexWorker] 자산 비활성으로 색인 취소 - jobId: {}, assetId: {}",
                    current.jobId(), current.assetId());
            return new BatchStepResult(null, effectiveBatchSize, true);
        }
        AssetIndexGrantProvider.JobAssetGrant grant =
                ((AssetIndexGrantProvider.GrantOutcome.Issued) grantOutcome).grant();
        int startPage = current.nextPage();
        int endPage = Math.min(current.totalPages(), startPage + effectiveBatchSize - 1);

        BrainIndexWire.BatchRequest request = new BrainIndexWire.BatchRequest(
                BrainIndexWire.CONTRACT_VERSION,
                current.jobId().toString(),
                current.attempt(),
                current.fenceToken(),
                String.valueOf(current.noteId()),
                String.valueOf(current.assetId()),
                BrainIndexWire.ASSET_KIND_NOTE_ASSET,
                BrainIndexWire.MIME_PDF,
                current.sha256(),
                grant.byteSize(),
                current.totalPages(),
                startPage,
                endPage,
                current.extractionVersion(),
                grant.readUrl());

        // 2. DB 트랜잭션 밖에서 Brain 동기 batch API 호출 (호출 중 lease heartbeat 갱신)
        BrainIndexWire.BatchResponse response;
        ScheduledExecutorService tempHeartbeat = null;
        ScheduledFuture<?> heartbeatFuture = null;
        try {
            ScheduledExecutorService hbExec = this.heartbeatScheduler;
            if (hbExec == null) {
                tempHeartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "asset-index-heartbeat-once");
                    t.setDaemon(true);
                    return t;
                });
                hbExec = tempHeartbeat;
            }
            long renewIntervalMs = Math.max(500L, properties.leaseTtl().toMillis() / 3L);
            heartbeatFuture = hbExec.scheduleWithFixedDelay(
                    () -> renewLeaseSafely(current),
                    renewIntervalMs,
                    renewIntervalMs,
                    TimeUnit.MILLISECONDS);
            response = callTimeoutOverride != null
                    ? client.indexBatch(request, callTimeoutOverride)
                    : client.indexBatch(request);
        } catch (BrainIndexCallException e) {
            if (e.kind() == BrainIndexCallException.Kind.STALE_LEASE) {
                // 다른 워커가 더 높은 attempt/fence로 takeover한 상태이므로 DB 행을 건드리지 않고 즉시 중단한다.
                log.info("[AssetIndexWorker] Brain stale lease/fence(409) 수신으로 즉시 중단(fenced-out) - jobId: {}, attempt: {}",
                        current.jobId(), current.attempt());
                return new BatchStepResult(null, effectiveBatchSize, true);
            }
            handleCallException(current, e);
            return new BatchStepResult(null, effectiveBatchSize, false);
        } catch (RuntimeException e) {
            Duration backoff = AssetIndexCoordinationService.computeBackoff(
                    properties.retryBackoff(), current.batchRetryCount());
            jobStore.recordRetryableFailure(
                    current.jobId(), current.fenceToken(), current.leaseOwner(), "UNEXPECTED_ERROR", backoff);
            log.warn("[AssetIndexWorker] 배치 호출 예기치 못한 오류 - jobId: {}, pages: {}..{}",
                    current.jobId(), startPage, endPage);
            return new BatchStepResult(null, effectiveBatchSize, false);
        } finally {
            if (heartbeatFuture != null) {
                heartbeatFuture.cancel(false);
            }
            if (tempHeartbeat != null) {
                tempHeartbeat.shutdownNow();
            }
        }

        // 3. 다음 배치 크기 결정:
        //    스캔 페이지가 감지되면 scanBatchSize(5쪽) 유지/축소, 텍스트 전용이 확인된 경우에만 textBatchSize(20쪽)로 가속.
        int nextBatchSize = isScanHeavy(response) ? properties.scanBatchSize() : properties.textBatchSize();
        int nextPage = endPage + 1;
        int processedPages = nonNullInt(response.processedPages());
        int indexedPages = nonNullInt(response.indexedPages());
        int succeededPages = nonNullInt(response.succeededPages());
        int limitedPages = nonNullInt(response.limitedPages());
        int failedPages = nonNullInt(response.failedPages());
        AssetIndexJobStatus nextStatus;
        try {
            nextStatus = resolveNextStatus(current.totalPages(), endPage, response);
        } catch (BrainIndexCallException e) {
            handleCallException(current, e);
            return new BatchStepResult(null, effectiveBatchSize, false);
        }

        // 4. 펜싱된 DB 진행 반영 (삭제·취소·takeover로 펜스를 잃었으면 0 rows -> 즉시 중단)
        boolean updated = jobStore.recordBatchProgress(
                current.jobId(),
                current.fenceToken(),
                current.leaseOwner(),
                nextPage,
                processedPages,
                indexedPages,
                succeededPages,
                limitedPages,
                failedPages,
                nextStatus,
                properties.leaseTtl());
        if (!updated) {
            log.info("[AssetIndexWorker] 펜스 상실 또는 취소로 배치 결과 폐기 - jobId: {}, assetId: {}, pages: {}..{}",
                    current.jobId(), current.assetId(), startPage, endPage);
            return new BatchStepResult(null, nextBatchSize, true);
        }

        if (nextStatus.isTerminal()) {
            log.info("[AssetIndexWorker] 색인 완료 - jobId: {}, assetId: {}, status: {}, indexed: {}/{}",
                    current.jobId(), current.assetId(), nextStatus, indexedPages, current.totalPages());
            return new BatchStepResult(null, nextBatchSize, false);
        }

        AssetIndexJob advanced = new AssetIndexJob(
                current.jobId(),
                current.noteId(),
                current.assetId(),
                current.userId(),
                current.sha256(),
                current.extractionVersion(),
                current.totalPages(),
                AssetIndexJobStatus.RUNNING,
                nextPage,
                processedPages,
                indexedPages,
                succeededPages,
                limitedPages,
                failedPages,
                current.attempt(),
                0,
                current.maxBatchRetries(),
                current.fenceToken(),
                current.leaseOwner(),
                current.leaseExpiresAt(),
                null,
                current.createdAt(),
                current.updatedAt());
        return new BatchStepResult(advanced, nextBatchSize, false);
    }

    private void renewLeaseSafely(AssetIndexJob job) {
        try {
            boolean renewed = jobStore.renewLease(
                    job.jobId(), job.fenceToken(), job.leaseOwner(), properties.leaseTtl());
            if (!renewed) {
                log.debug("[AssetIndexWorker] lease 갱신 실패(취소 또는 takeover) - jobId: {}", job.jobId());
            }
        } catch (RuntimeException e) {
            log.warn("[AssetIndexWorker] lease 갱신 중 일시 오류 - jobId: {}", job.jobId());
        }
    }

    private void handleCallException(AssetIndexJob current, BrainIndexCallException e) {
        if (e.kind() == BrainIndexCallException.Kind.REVOKED) {
            jobStore.markCanceledIfOwned(
                    current.jobId(), current.fenceToken(), current.leaseOwner(), e.safeErrorCode());
            log.info("[AssetIndexWorker] Brain revoke(409) 수신으로 색인 중단 - jobId: {}, assetId: {}",
                    current.jobId(), current.assetId());
            return;
        }
        if (e.isRetryable()) {
            Duration backoff = AssetIndexCoordinationService.computeBackoff(
                    properties.retryBackoff(), current.batchRetryCount());
            jobStore.recordRetryableFailure(
                    current.jobId(), current.fenceToken(), current.leaseOwner(), e.safeErrorCode(), backoff);
            log.warn("[AssetIndexWorker] 재시도 가능 오류로 백오프 예약 - jobId: {}, error: {}",
                    current.jobId(), e.safeErrorCode());
            return;
        }
        jobStore.markTerminalFailure(
                current.jobId(), current.fenceToken(), current.leaseOwner(), e.safeErrorCode());
        log.warn("[AssetIndexWorker] 비재시도 오류로 색인 실패 처리 - jobId: {}, error: {}",
                current.jobId(), e.safeErrorCode());
    }

    private static boolean isScanHeavy(BrainIndexWire.BatchResponse response) {
        if (response.vlmCalls() != null && response.vlmCalls() > 0) {
            return true;
        }
        if (response.pages() == null) {
            return false;
        }
        return response.pages().stream()
                .anyMatch(p -> "scan_vlm".equals(p.extractionMethod()));
    }

    private static int nonNullInt(Integer value) {
        return value != null ? value : 0;
    }

    static AssetIndexJobStatus resolveNextStatus(
            int totalPages, int endPage, BrainIndexWire.BatchResponse response) {
        int processed = nonNullInt(response.processedPages());
        if (endPage >= totalPages) {
            // 마지막 페이지 구간에서 누락된 페이지가 있거나 INDEXING 응답이면 절대 READY로 승격하지 않는다.
            if (processed < totalPages || "INDEXING".equals(response.indexStatus())) {
                throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
            }
        } else if (processed < totalPages) {
            return AssetIndexJobStatus.RUNNING;
        }
        if (response.indexStatus() != null) {
            switch (response.indexStatus()) {
                case "READY" -> {
                    return AssetIndexJobStatus.READY;
                }
                case "READY_WITH_LIMITATIONS" -> {
                    return AssetIndexJobStatus.READY_WITH_LIMITATIONS;
                }
                case "FAILED" -> {
                    return AssetIndexJobStatus.FAILED;
                }
                default -> {
                    throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
                }
            }
        }
        throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
    }
}
