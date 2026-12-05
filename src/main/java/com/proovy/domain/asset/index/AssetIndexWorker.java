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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;

/**
 * Note Asset PDF 전용 색인 워커.
 * <p>
 * 풀이 실행 슬롯({@code RunCoordinator})과 완전히 분리된 스레드 풀·세마포어·lease·fence 소유권으로
 * {@code asset_index_jobs}를 페이지 조각(bounded batch) 단위로 처리한다.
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
    private final Semaphore slots;
    private volatile ScheduledExecutorService scheduler;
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

    @Override
    public void start() {
        if (!properties.workerEnabled()) {
            log.info("[AssetIndexWorker] proovy.index.worker-enabled=false; 백그라운드 워커를 시작하지 않습니다.");
            return;
        }
        if (brainIndexClientProvider.getIfAvailable() == null) {
            log.warn("[AssetIndexWorker] BrainIndexClient 빈이 없어 색인 워커를 시작하지 않습니다.");
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        AtomicInteger workerSeq = new AtomicInteger(1);
        this.executor = Executors.newFixedThreadPool(properties.maxConcurrentJobs(), r -> {
            Thread t = new Thread(r, "asset-index-worker-" + workerSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "asset-index-scheduler");
            t.setDaemon(true);
            return t;
        });
        long pollMs = properties.pollInterval().toMillis();
        long revokeMs = properties.revokePollInterval().toMillis();
        scheduler.scheduleWithFixedDelay(this::pollAndDispatch, 0L, pollMs, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(this::drainRevokesSafely, revokeMs, revokeMs, TimeUnit.MILLISECONDS);
        log.info("[AssetIndexWorker] 시작됨 - owner: {}, maxConcurrentJobs: {}, textBatch: {}, scanBatch: {}",
                workerOwner, properties.maxConcurrentJobs(), properties.textBatchSize(), properties.scanBatchSize());
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ScheduledExecutorService sched = this.scheduler;
        if (sched != null) {
            sched.shutdownNow();
        }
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

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 10;
    }

    private void pollAndDispatch() {
        if (!running.get()) {
            return;
        }
        while (running.get() && slots.tryAcquire()) {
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

    /** claim된 job을 끝까지(완료·재시도 예약·취소·펜스 상실) 배치 단위로 실행한다. */
    public void processClaimedJob(AssetIndexJob claimed) {
        AssetIndexJob current = claimed;
        int batchSize = properties.textBatchSize();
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

    /**
     * claim된 job의 현재 cursor({@code nextPage})에서 정확히 한 배치만 실행하고 DB 상태를 갱신한다.
     * 재시작/삭제 경합 통합 테스트에서 중간 단계를 결정적으로 검증할 때도 사용한다.
     */
    public BatchStepResult executeSingleBatch(AssetIndexJob current, int requestedBatchSize) {
        BrainIndexClient client = brainIndexClientProvider.getIfAvailable();
        if (client == null) {
            log.warn("[AssetIndexWorker] BrainIndexClient 없음 - jobId: {}", current.jobId());
            return new BatchStepResult(null, requestedBatchSize, false);
        }
        int effectiveBatchSize = Math.max(1, Math.min(BrainIndexWire.MAX_BATCH_PAGES, requestedBatchSize));

        // 1. 자산 ACTIVE + job RUNNING/fence 유효성 확인 후 job 전용 단기 서명 URL 발급
        Optional<AssetIndexGrantProvider.JobAssetGrant> grantOpt = grantProvider.issueGrantFor(current);
        if (grantOpt.isEmpty()) {
            jobStore.markCanceledIfOwned(
                    current.jobId(), current.fenceToken(), current.leaseOwner(), "asset_unavailable");
            log.info("[AssetIndexWorker] 자산 비활성 또는 소유권 상실로 색인 중단 - jobId: {}, assetId: {}",
                    current.jobId(), current.assetId());
            return new BatchStepResult(null, effectiveBatchSize, true);
        }

        AssetIndexGrantProvider.JobAssetGrant grant = grantOpt.get();
        int startPage = current.nextPage();
        int endPage = Math.min(current.totalPages(), startPage + effectiveBatchSize - 1);

        BrainIndexWire.BatchRequest request = new BrainIndexWire.BatchRequest(
                BrainIndexWire.CONTRACT_VERSION,
                current.jobId().toString(),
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

        // 2. DB 트랜잭션 밖에서 Brain 동기 batch API 호출
        BrainIndexWire.BatchResponse response;
        try {
            response = client.indexBatch(request);
        } catch (BrainIndexCallException e) {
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
        }

        // 3. 다음 배치 크기 결정(스캔 페이지가 감지되면 scanBatchSize로 축소)
        int nextBatchSize = isScanHeavy(response) ? properties.scanBatchSize() : effectiveBatchSize;
        int nextPage = endPage + 1;
        AssetIndexJobStatus nextStatus = resolveNextStatus(current.totalPages(), endPage, response);

        // 4. 펜싱된 DB 진행 반영 (삭제·취소·takeover로 펜스를 잃었으면 0 rows -> 즉시 중단)
        boolean updated = jobStore.recordBatchProgress(
                current.jobId(),
                current.fenceToken(),
                current.leaseOwner(),
                nextPage,
                response.processedPages(),
                response.indexedPages(),
                response.succeededPages(),
                response.limitedPages(),
                response.failedPages(),
                nextStatus,
                properties.leaseTtl());
        if (!updated) {
            log.info("[AssetIndexWorker] 펜스 상실 또는 취소로 배치 결과 폐기 - jobId: {}, assetId: {}, pages: {}..{}",
                    current.jobId(), current.assetId(), startPage, endPage);
            return new BatchStepResult(null, nextBatchSize, true);
        }

        if (nextStatus.isTerminal()) {
            log.info("[AssetIndexWorker] 색인 완료 - jobId: {}, assetId: {}, status: {}, indexed: {}/{}",
                    current.jobId(), current.assetId(), nextStatus, response.indexedPages(), current.totalPages());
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
                response.processedPages(),
                response.indexedPages(),
                response.succeededPages(),
                response.limitedPages(),
                response.failedPages(),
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
        if (response.vlmCalls() > 0) {
            return true;
        }
        if (response.pages() == null) {
            return false;
        }
        return response.pages().stream()
                .anyMatch(p -> "scan_vlm".equals(p.extractionMethod()));
    }

    static AssetIndexJobStatus resolveNextStatus(
            int totalPages, int endPage, BrainIndexWire.BatchResponse response) {
        boolean finished = endPage >= totalPages || response.processedPages() >= totalPages;
        if (!finished) {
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
                    // fall through to count-based computation
                }
            }
        }
        int usable = response.succeededPages() + response.limitedPages();
        if (usable <= 0) {
            return AssetIndexJobStatus.FAILED;
        }
        if (response.failedPages() > 0 || response.limitedPages() > 0) {
            return AssetIndexJobStatus.READY_WITH_LIMITATIONS;
        }
        return AssetIndexJobStatus.READY;
    }
}
