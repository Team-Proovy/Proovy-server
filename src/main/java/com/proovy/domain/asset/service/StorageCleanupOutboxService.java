package com.proovy.domain.asset.service;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.entity.StorageCleanupOutbox;
import com.proovy.domain.asset.entity.StorageReconcileState;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.repository.StorageCleanupOutboxRepository;
import com.proovy.domain.asset.repository.StorageReconcileStateRepository;
import com.proovy.domain.conversation.repository.TurnAttachmentRepository;
import com.proovy.global.maintenance.DbDeadlineSupport;
import com.proovy.global.infra.gcs.GcsDeadlineContext;
import com.proovy.global.infra.gcs.GcsService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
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
public class StorageCleanupOutboxService {

    private static final int CLAIM_SECONDS = 120;
    private static final int RETRY_DELAY_SECONDS = 60;
    private static final int RECONCILE_LEASE_SECONDS = 120;
    static final String ORPHAN_RECONCILER_NAME = "orphan_storage_reconciler";
    private static final String RECONCILE_PREFIX = "users/";
    static final int RECONCILE_PAGE_SIZE = 200;
    static final int RECONCILE_MAX_PAGES_PER_RUN = 5;
    static final long RECONCILE_TIME_BUDGET_MS = 15_000L;
    static final int DEFAULT_OUTBOX_BATCH_SIZE = 200;
    private static final java.util.regex.Pattern CONFIRMED_OBJECT_KEY_PATTERN =
            java.util.regex.Pattern.compile("^users/[0-9]+/notes/[0-9]+/confirmed/[^/]+\\z",
                    java.util.regex.Pattern.DOTALL);
    private static final java.util.regex.Pattern TRACKED_THUMBNAIL_KEY_PATTERN =
            java.util.regex.Pattern.compile("^users/[0-9]+/notes/[0-9]+/thumbnails/[^/]+_t2_thumb\\.jpg\\z",
                    java.util.regex.Pattern.DOTALL);

    private final StorageCleanupOutboxRepository outboxRepository;
    private final AssetRepository assetRepository;
    private final TurnAttachmentRepository turnAttachmentRepository;
    private final StorageReconcileStateRepository reconcileStateRepository;
    private final GcsService gcsService;
    private final PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    public StorageCleanupOutboxService(StorageCleanupOutboxRepository outboxRepository,
                                       AssetRepository assetRepository,
                                       TurnAttachmentRepository turnAttachmentRepository,
                                       StorageReconcileStateRepository reconcileStateRepository,
                                       GcsService gcsService,
                                       PlatformTransactionManager transactionManager) {
        this.outboxRepository = outboxRepository;
        this.assetRepository = assetRepository;
        this.turnAttachmentRepository = turnAttachmentRepository;
        this.reconcileStateRepository = reconcileStateRepository;
        this.gcsService = gcsService;
        this.transactionManager = transactionManager;
    }

    public StorageCleanupOutboxService(StorageCleanupOutboxRepository outboxRepository,
                                       AssetRepository assetRepository,
                                       TurnAttachmentRepository turnAttachmentRepository,
                                       GcsService gcsService,
                                       PlatformTransactionManager transactionManager) {
        this(outboxRepository, assetRepository, turnAttachmentRepository, null, gcsService, transactionManager);
    }

    public StorageCleanupOutboxService(StorageCleanupOutboxRepository outboxRepository,
                                       AssetRepository assetRepository,
                                       GcsService gcsService,
                                       PlatformTransactionManager transactionManager) {
        this(outboxRepository, assetRepository, null, null, gcsService, transactionManager);
    }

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

    /** Persists cleanup work in the caller's transaction for a later bounded drain. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueInCurrentTxUntil(List<CleanupTarget> targets, long deadlineNanos,
                                        java.util.function.LongSupplier clock) {
        for (CleanupTarget target : targets) {
            applyDbDeadline(deadlineNanos, clock);
            enqueueInCurrentTx(target.objectKey(), target.generation(), target.notBefore());
        }
        DbDeadlineSupport.requireRemainingMs(deadlineNanos, clock, RECONCILE_TIME_BUDGET_MS);
    }

    private void applyDbDeadline(long deadlineNanos, java.util.function.LongSupplier clock) {
        if (DbDeadlineSupport.isBounded(deadlineNanos)) {
            DbDeadlineSupport.applyToEntityManager(entityManager, deadlineNanos, clock, RECONCILE_TIME_BUDGET_MS);
        }
    }

    /**
     * 별도 트랜잭션(REQUIRES_NEW)으로 outbox에 등록한다 (예: confirm 롤백 시 고아 객체 정리).
     */
    public Long enqueueRequiresNew(String objectKey, Long generation, LocalDateTime notBefore) {
        return enqueueRequiresNewUntil(objectKey, generation, notBefore, Long.MAX_VALUE, null);
    }

    /**
     * 절대 {@code deadlineNanos} 예산 안에서만 별도 트랜잭션(REQUIRES_NEW)으로 outbox에 등록한다.
     * bounded 호출이 이미 만료된 경우 무제한 폴백하지 않고 즉시 예외를 발생시킨다.
     */
    public Long enqueueRequiresNewUntil(String objectKey, Long generation, LocalDateTime notBefore,
                                        long deadlineNanos, java.util.function.LongSupplier nanoTimeSupplier) {
        if (objectKey == null || objectKey.isBlank()) {
            return null;
        }
        StorageCleanupOutbox saved = executeRequiresNewUntil(
                () -> outboxRepository.saveAndFlush(StorageCleanupOutbox.builder()
                        .objectKey(objectKey)
                        .generation(generation)
                        .notBefore(notBefore != null ? notBefore : LocalDateTime.now())
                        .build()),
                deadlineNanos,
                nanoTimeSupplier);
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

    public boolean deleteOutboxIfNeverClaimedInCurrentTx(Long outboxId) {
        if (outboxId == null || outboxId <= 0) {
            return true;
        }
        return outboxRepository.deleteIfNeverClaimed(outboxId) > 0;
    }

    public boolean deleteOutboxIfNeverClaimedRequiresNew(Long outboxId) {
        if (outboxId == null || outboxId <= 0) {
            return true;
        }
        return Boolean.TRUE.equals(executeRequiresNew(() -> outboxRepository.deleteIfNeverClaimed(outboxId) > 0));
    }

    public boolean isNeverClaimed(Long outboxId) {
        if (outboxId == null || outboxId <= 0) {
            return true;
        }
        return Boolean.TRUE.equals(executeRequiresNew(() -> outboxRepository.existsNeverClaimed(outboxId)));
    }

    /**
     * 기존 안전망 outbox 행이 아직 남아 있으면 즉시 실행 대상(notBefore=now)으로 당기고,
     * 이미 먼저 sweep되어 사라진 경우에는 늦은 GCS 쓰기 수거를 위해 동일 키의 새 outbox 행을 영속 등록한다.
     */
    public void expediteOrReEnqueueRequiresNew(Long outboxId, String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        executeRequiresNew(() -> {
            LocalDateTime now = LocalDateTime.now();
            if (outboxId != null && outboxId > 0) {
                var existing = outboxRepository.findById(outboxId);
                if (existing.isPresent()) {
                    StorageCleanupOutbox item = existing.get();
                    if (item.getClaimedUntil() == null || !item.getClaimedUntil().isAfter(now)) {
                        item.recordFailure(item.getLastError(), now);
                        outboxRepository.saveAndFlush(item);
                        return true;
                    }
                    // 이미 다른 워커가 선점 중인 경우, 늦은 쓰기를 대비해 별도 후속 sweep 행을 추가한다.
                }
            }
            outboxRepository.saveAndFlush(StorageCleanupOutbox.builder()
                    .objectKey(objectKey)
                    .generation(null)
                    .notBefore(now)
                    .build());
            return true;
        });
    }

    public record OutboxBatchResult(int processed, boolean deferred) {
    }

    public record ReconcileResult(
            int pagesScanned,
            int orphansDeleted,
            int missingGenerationSkipped,
            boolean leaseAcquired,
            boolean deferred,
            boolean cursorReset) {
    }

    private record AcquiredReconcileLease(String leaseToken, String pageToken, long cursorVersion) {
    }

    public void processDueOutboxItems() {
        LocalDateTime now = LocalDateTime.now();
        List<StorageCleanupOutbox> due = outboxRepository.findDueItems(now);
        if (!due.isEmpty()) {
            processItems(due);
        }
    }

    public int processDueOutboxItems(long timeBudgetMs) {
        return processDueOutboxItems(timeBudgetMs, System::nanoTime);
    }

    int processDueOutboxItems(long timeBudgetMs, java.util.function.LongSupplier nanoTimeSupplier) {
        long boundedBudgetMs = Math.max(1L, timeBudgetMs);
        long deadlineNanos = nanoTimeSupplier.getAsLong() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(boundedBudgetMs);
        return processDueOutboxItemsBounded(DEFAULT_OUTBOX_BATCH_SIZE, deadlineNanos, nanoTimeSupplier).processed();
    }

    public OutboxBatchResult processDueOutboxItemsBounded(
            int batchSize, long deadlineNanos, java.util.function.LongSupplier nanoTimeSupplier) {
        int boundedBatch = Math.max(1, batchSize);
        if (nanoTimeSupplier != null && nanoTimeSupplier.getAsLong() >= deadlineNanos) {
            return new OutboxBatchResult(0, true);
        }
        LocalDateTime now = LocalDateTime.now();
        int processed;
        boolean hasMore;
        try {
            List<StorageCleanupOutbox> due = executeRequiresNewUntil(
                    () -> outboxRepository.findDueItems(
                            now, org.springframework.data.domain.PageRequest.of(0, boundedBatch + 1)),
                    deadlineNanos, nanoTimeSupplier);
            hasMore = due.size() > boundedBatch;
            List<StorageCleanupOutbox> slice = hasMore ? due.subList(0, boundedBatch) : due;
            processed = processItems(slice, deadlineNanos, nanoTimeSupplier);
        } catch (RuntimeException failure) {
            if (DbDeadlineSupport.isBudgetExhaustion(failure, deadlineNanos, nanoTimeSupplier)) {
                return new OutboxBatchResult(0, true);
            }
            throw failure;
        }
        boolean timedOut = nanoTimeSupplier != null && nanoTimeSupplier.getAsLong() >= deadlineNanos;
        return new OutboxBatchResult(processed, hasMore || timedOut);
    }

    private record PageSnapshotResult(
            java.util.Set<String> protectedKeys,
            java.util.Set<String> abandonedActivePendingThumbKeys) {
    }

    private record PageReconcileOutcome(boolean completed, int deletedCount, int missingGenerationSkipped) {
    }

    /**
     * 버킷(GCS) 실물 객체와 DB(Asset·TurnAttachment·Outbox)를 bounded paging + 배치 조회로 지속 대조하여,
     * 마지막 outbox sweep 이후 뒤늦게 도착한 신규 tracked 승격 원본(/confirmed/)·tracked 썸네일(_t2_thumb.jpg)
     * 고아 객체를 generation-match 삭제로 발견·수거한다.
     *
     * <p>페이지 커서는 {@code storage_reconcile_state} 테이블에 배타적 DB lease와 단조 {@code cursor_version} CAS로
     * 영속화되어 중복 Job·공개 Server 경합 시 커서 역행이나 유실을 방지한다.
     * 확정된 무효 토큰({@link GcsService.InvalidPageTokenException})일 때만 커서를 초기화하며,
     * 일시적 GCS 목록 조회 오류 시 커서 체크포인트를 보존하고 호출자에게 예외를 전파한다.
     * generation 메타데이터가 없는 목록 항목은 unconditional 삭제하지 않고 fail-closed 건너뛴다.
     */
    public void reconcileOrphanStorageObjects() {
        reconcileOrphanStorageObjects(RECONCILE_MAX_PAGES_PER_RUN, RECONCILE_TIME_BUDGET_MS, System::nanoTime);
    }

    public ReconcileResult reconcileOrphanStorageObjects(int maxPages, long timeBudgetMs) {
        return reconcileOrphanStorageObjects(maxPages, timeBudgetMs, System::nanoTime);
    }

    void reconcileOrphanStorageObjects(long timeBudgetMs) {
        reconcileOrphanStorageObjects(RECONCILE_MAX_PAGES_PER_RUN, timeBudgetMs, System::nanoTime);
    }

    void reconcileOrphanStorageObjects(long timeBudgetMs, java.util.function.LongSupplier nanoTimeSupplier) {
        reconcileOrphanStorageObjects(RECONCILE_MAX_PAGES_PER_RUN, timeBudgetMs, nanoTimeSupplier);
    }

    public ReconcileResult reconcileOrphanStorageObjects(int maxPages, long timeBudgetMs,
                                                         java.util.function.LongSupplier nanoTimeSupplier) {
        int boundedMaxPages = Math.max(1, maxPages);
        long boundedBudgetMs = Math.max(1L, timeBudgetMs);
        long deadlineNanos = nanoTimeSupplier.getAsLong()
                + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(boundedBudgetMs);
        return reconcileOrphanStorageObjectsUntil(boundedMaxPages, deadlineNanos, nanoTimeSupplier);
    }

    public ReconcileResult reconcileOrphanStorageObjectsUntil(
            int maxPages, long deadlineNanos, java.util.function.LongSupplier nanoTimeSupplier) {
        int boundedMaxPages = Math.max(1, maxPages);
        java.util.function.LongSupplier clock = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
        if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
            return new ReconcileResult(0, 0, 0, false, true, false);
        }

        AcquiredReconcileLease lease = acquireReconcileLease(deadlineNanos, clock);
        if (reconcileStateRepository != null && lease == null) {
            log.info("[CleanupReconcile] 다른 인스턴스/Job이 유효한 대조 커서 lease를 보유 중이어서 건너뜀");
            return new ReconcileResult(0, 0, 0, false, true, false);
        }

        String leaseToken = lease != null ? lease.leaseToken() : null;
        long expectedVersion = lease != null ? lease.cursorVersion() : 0L;
        String pageToken = lease != null ? lease.pageToken() : null;
        int pagesScanned = 0;
        int orphansDeleted = 0;
        int missingGenSkipped = 0;
        boolean deferred = false;
        boolean cursorReset = false;

        try {
            while (pagesScanned < boundedMaxPages && !DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                GcsService.ListedBlobPage page;
                long listDeadlineNanos = reserveCleanupMargin(deadlineNanos, clock);
                try (var gcsScope = GcsDeadlineContext.scope(listDeadlineNanos, clock)) {
                    page = gcsService.listObjectsPage(RECONCILE_PREFIX, pageToken, RECONCILE_PAGE_SIZE);
                    if (page == null) {
                        log.warn("[CleanupReconcile] GCS 페이지 목록 조회가 null 응답 반환 (무제한 listObjects 폴백 금지, 커서 보존 후 실패 전파) - pageTokenPresent={}",
                                pageToken != null);
                        throw new com.proovy.global.exception.BusinessException(
                                com.proovy.global.response.ErrorCode.COMMON500);
                    }
                } catch (GcsService.InvalidPageTokenException invalidTokenEx) {
                    log.warn("[CleanupReconcile] 무효/만료 GCS 페이지 커서 확정 - 다음 주기에서 처음부터 재스캔하도록 CAS 커서 초기화 시도: {}",
                            invalidTokenEx.getMessage());
                    boolean resetApplied = false;
                    if (pageToken != null && !DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                        try {
                            resetApplied = advanceReconcileCursorCas(
                                    leaseToken, expectedVersion, null, false, deadlineNanos, clock);
                        } catch (RuntimeException resetEx) {
                            log.warn("[CleanupReconcile] 무효 토큰 커서 초기화가 남은 예산 내 완료되지 못해 다음 주기로 이월: {}",
                                    resetEx.getMessage());
                        }
                    }
                    if (!resetApplied) {
                        log.warn("[CleanupReconcile] 무효 토큰 커서 초기화 미적용(CAS 상실 또는 예산 소진) - 경합/예산 이월 보고 (expectedVersion={})",
                                expectedVersion);
                    }
                    return new ReconcileResult(pagesScanned, orphansDeleted, missingGenSkipped, true, true, resetApplied);
                } catch (RuntimeException transientEx) {
                    // 일시적/비복구 GCS 목록 조회 오류 시 기존 DB 커서 체크포인트를 보존하고 호출자에게 전파한다.
                    log.warn("[CleanupReconcile] GCS 페이지 목록 조회 실패 (DB 커서 보존 후 실패 전파) - pageTokenPresent={}, error={}",
                            pageToken != null, transientEx.getMessage());
                    throw transientEx;
                }

                pagesScanned++;
                List<GcsService.ListedBlob> blobs = page.blobs();
                boolean pageCompleted = true;
                if (blobs != null && !blobs.isEmpty()) {
                    PageReconcileOutcome outcome = reconcilePageBlobs(blobs, deadlineNanos, clock);
                    pageCompleted = outcome.completed();
                    orphansDeleted += outcome.deletedCount();
                    missingGenSkipped += outcome.missingGenerationSkipped();
                }
                if (!pageCompleted) {
                    // 현재 페이지 처리 중 시간 예산에 도달하면 DB 커서를 넘기지 않아 다음 주기가 잔여 후보를 이어 처리한다.
                    deferred = true;
                    break;
                }

                // 예산이 이미 소진된 경우 새 grace timeout을 할당하지 않고 커서 전진을 이월한다(다음 주기가 멱등 재스캔).
                if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                    log.info("[CleanupReconcile] 페이지 처리 후 단계 예산 만료로 커서 전진 생략(이월) - expectedVersion={}",
                            expectedVersion);
                    deferred = true;
                    break;
                }

                String nextToken = (page.nextPageToken() != null && !page.nextPageToken().isBlank())
                        ? page.nextPageToken()
                        : null;
                boolean advanced;
                try {
                    advanced = advanceReconcileCursorCas(
                            leaseToken, expectedVersion, nextToken, nextToken == null, deadlineNanos, clock);
                } catch (RuntimeException casEx) {
                    log.warn("[CleanupReconcile] 커서 CAS가 남은 예산 내 완료되지 못해 다음 주기로 이월 - expectedVersion={}, error={}",
                            expectedVersion, casEx.getMessage());
                    deferred = true;
                    break;
                }
                if (!advanced) {
                    log.warn("[CleanupReconcile] 대조 커서 CAS/lease 소유권 상실로 스캔 중단 (후속 워커 커서 보존) - expectedVersion={}",
                            expectedVersion);
                    deferred = true;
                    break;
                }
                expectedVersion++;
                pageToken = nextToken;
                if (nextToken == null) {
                    break;
                }
            }
            if (pageToken != null || DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
                deferred = true;
            }
            return new ReconcileResult(pagesScanned, orphansDeleted, missingGenSkipped, true, deferred, cursorReset);
        } finally {
            releaseReconcileLease(leaseToken, deadlineNanos, clock);
        }
    }

    private static long reserveCleanupMargin(long deadlineNanos, java.util.function.LongSupplier clock) {
        if (!DbDeadlineSupport.isBounded(deadlineNanos)) {
            return Long.MAX_VALUE;
        }
        long remMs = DbDeadlineSupport.remainingMs(deadlineNanos, clock, RECONCILE_TIME_BUDGET_MS);
        if (remMs <= 100L) {
            return deadlineNanos;
        }
        long reserveMs = Math.min(40L, remMs / 5L);
        return deadlineNanos - java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(reserveMs);
    }

    public String currentReconcileCursor() {
        return loadReconcileCursor();
    }

    void resetReconcileCursor() {
        if (reconcileStateRepository == null) {
            return;
        }
        executeRequiresNew(() -> reconcileStateRepository.resetCursor(
                ORPHAN_RECONCILER_NAME, RECONCILE_PREFIX, LocalDateTime.now()));
    }

    private AcquiredReconcileLease acquireReconcileLease(long deadlineNanos,
                                                         java.util.function.LongSupplier clock) {
        if (reconcileStateRepository == null) {
            return null;
        }
        String token = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime leaseUntil = now.plusSeconds(RECONCILE_LEASE_SECONDS);
        return executeRequiresNewUntil(() -> {
            reconcileStateRepository.ensureRowExists(ORPHAN_RECONCILER_NAME, RECONCILE_PREFIX, now);
            DbDeadlineSupport.applyToEntityManager(
                    entityManager, deadlineNanos, clock, RECONCILE_TIME_BUDGET_MS);
            int acquired = reconcileStateRepository.acquireLeaseIfAvailable(
                    ORPHAN_RECONCILER_NAME, token, leaseUntil, now);
            if (acquired == 0) {
                return null;
            }
            DbDeadlineSupport.applyToEntityManager(
                    entityManager, deadlineNanos, clock, RECONCILE_TIME_BUDGET_MS);
            StorageReconcileState state = reconcileStateRepository.findById(ORPHAN_RECONCILER_NAME).orElse(null);
            if (state == null || !token.equals(state.getLeaseToken())) {
                return null;
            }
            String currentToken = (RECONCILE_PREFIX.equals(state.getPrefix())
                    && state.getPageToken() != null && !state.getPageToken().isBlank())
                    ? state.getPageToken()
                    : null;
            return new AcquiredReconcileLease(token, currentToken, state.getCursorVersion());
        }, deadlineNanos, clock);
    }

    private boolean advanceReconcileCursorCas(String leaseToken, long expectedVersion,
                                              String nextToken, boolean completed,
                                              long deadlineNanos, java.util.function.LongSupplier clock) {
        if (reconcileStateRepository == null) {
            return true;
        }
        if (leaseToken == null) {
            return false;
        }
        String normalized = (nextToken != null && !nextToken.isBlank()) ? nextToken : null;
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime renewedUntil = now.plusSeconds(RECONCILE_LEASE_SECONDS);
        LocalDateTime completedAt = completed ? now : null;
        return Boolean.TRUE.equals(executeRequiresNewUntil(() -> reconcileStateRepository.advanceCursorIfOwned(
                ORPHAN_RECONCILER_NAME,
                RECONCILE_PREFIX,
                leaseToken,
                expectedVersion,
                normalized,
                renewedUntil,
                now,
                completedAt) > 0, deadlineNanos, clock));
    }

    private void releaseReconcileLease(String leaseToken, long deadlineNanos,
                                       java.util.function.LongSupplier clock) {
        if (reconcileStateRepository == null || leaseToken == null) {
            return;
        }
        if (DbDeadlineSupport.isExpired(deadlineNanos, clock)) {
            log.info("[CleanupReconcile] 단계 예산 만료로 대조 커서 lease DB 해제 생략 (TTL 만료 후 자동 회수)");
            return;
        }
        try {
            executeRequiresNewUntil(() -> reconcileStateRepository.releaseLeaseIfOwned(
                    ORPHAN_RECONCILER_NAME, leaseToken, LocalDateTime.now()), deadlineNanos, clock);
        } catch (Exception e) {
            log.warn("[CleanupReconcile] 대조 커서 lease 해제 실패 (TTL 만료 후 자동 회수): {}", e.getMessage());
        }
    }

    private String loadReconcileCursor() {
        if (reconcileStateRepository == null) {
            return null;
        }
        return executeRequiresNew(() -> reconcileStateRepository.findById(ORPHAN_RECONCILER_NAME)
                .filter(state -> RECONCILE_PREFIX.equals(state.getPrefix()))
                .map(StorageReconcileState::getPageToken)
                .filter(token -> !token.isBlank())
                .orElse(null));
    }

    private PageReconcileOutcome reconcilePageBlobs(List<GcsService.ListedBlob> blobs, long deadlineNanos,
                                                    java.util.function.LongSupplier nanoTimeSupplier) {
        List<GcsService.ListedBlob> candidates = new ArrayList<>();
        java.util.Set<String> candidateKeys = new java.util.LinkedHashSet<>();
        for (GcsService.ListedBlob blob : blobs) {
            if (blob == null || blob.objectKey() == null || !isContinuouslyReconcilableKey(blob.objectKey())) {
                continue;
            }
            candidates.add(blob);
            candidateKeys.add(blob.objectKey());
        }
        if (candidates.isEmpty()) {
            return new PageReconcileOutcome(true, 0, 0);
        }

        // 페이지 전체 후보를 단일 REPEATABLE READ 스냅샷 + 3회 배치 IN 조회로 일괄 판정한다.
        if (DbDeadlineSupport.isExpired(deadlineNanos, nanoTimeSupplier)) {
            return new PageReconcileOutcome(false, 0, 0);
        }
        PageSnapshotResult snapshot = executeRepeatableReadReadOnlyUntil(
                () -> lookupProtectedKeysInBatch(candidateKeys, deadlineNanos, nanoTimeSupplier),
                deadlineNanos, nanoTimeSupplier);
        java.util.Set<String> protectedKeys = snapshot != null ? snapshot.protectedKeys() : java.util.Set.of();
        java.util.Set<String> abandonedPendingKeys = snapshot != null
                ? snapshot.abandonedActivePendingThumbKeys()
                : java.util.Set.of();

        int deletedCount = 0;
        int missingGenSkipped = 0;
        for (GcsService.ListedBlob blob : candidates) {
            String key = blob.objectKey();
            if (protectedKeys.contains(key)) {
                continue;
            }
            if (DbDeadlineSupport.isExpired(deadlineNanos, nanoTimeSupplier)) {
                log.info("[CleanupReconcile] 시간 예산 도달로 페이지 나머지 후보 수거를 다음 주기로 이월");
                return new PageReconcileOutcome(false, deletedCount, missingGenSkipped);
            }
            if (blob.generation() == null) {
                // Fail-closed: generation 없는 목록 항목은 unconditional 삭제하지 않고 건너뛴다.
                log.warn("[CleanupReconcile] generation 누락으로 고아 객체 삭제 건너뜀(fail-closed) - key: {}", key);
                missingGenSkipped++;
                continue;
            }
            try (var gcsScope = GcsDeadlineContext.scope(deadlineNanos, nanoTimeSupplier)) {
                gcsService.deleteFile(key, blob.generation());
                deletedCount++;
                log.info("[CleanupReconcile] 미참조 고아 GCS 객체 수거 완료 - key: {}, generation: {}",
                        key, blob.generation());
            } catch (Exception e) {
                if (DbDeadlineSupport.isExpired(deadlineNanos, nanoTimeSupplier)) {
                    // 예산 만료 시 무제한 outbox DB 쓰기를 시작하지 않고 현 페이지를 미완료로 반환해 다음 주기에 재처리한다.
                    log.info("[CleanupReconcile] 고아 객체 삭제 실패 시 단계 예산 소진으로 outbox 쓰기 생략 및 페이지 이월 - key: {}", key);
                    return new PageReconcileOutcome(false, deletedCount, missingGenSkipped);
                }
                log.warn("[CleanupReconcile] 미참조 고아 GCS 객체 삭제 실패 (outbox 이월) - key: {}, generation: {}, error: {}",
                        key, blob.generation(), e.getMessage());
                try {
                    enqueueRequiresNewUntil(key, blob.generation(),
                            LocalDateTime.now().plusSeconds(RETRY_DELAY_SECONDS), deadlineNanos, nanoTimeSupplier);
                } catch (Exception enqueueEx) {
                    log.warn("[CleanupReconcile] outbox 이월 기록이 남은 예산 내 실패하여 현 페이지를 보존 - key: {}, error: {}",
                            key, enqueueEx.getMessage());
                    return new PageReconcileOutcome(false, deletedCount, missingGenSkipped);
                }
            }
            if (abandonedPendingKeys.contains(key) && assetRepository != null) {
                if (DbDeadlineSupport.isExpired(deadlineNanos, nanoTimeSupplier)) {
                    return new PageReconcileOutcome(false, deletedCount, missingGenSkipped);
                }
                try {
                    executeRequiresNewUntil(
                            () -> assetRepository.clearAbandonedActivePendingThumbnail(key),
                            deadlineNanos, nanoTimeSupplier);
                } catch (Exception clearEx) {
                    log.warn("[CleanupReconcile] abandoned pending 표식 해제 예산 초과로 이월 - key: {}, error: {}",
                            key, clearEx.getMessage());
                    return new PageReconcileOutcome(false, deletedCount, missingGenSkipped);
                }
            }
        }
        return new PageReconcileOutcome(true, deletedCount, missingGenSkipped);
    }

    private PageSnapshotResult lookupProtectedKeysInBatch(java.util.Set<String> candidateKeys,
                                                          long deadlineNanos,
                                                          java.util.function.LongSupplier nanoTimeSupplier) {
        java.util.Set<String> protectedKeys = new java.util.HashSet<>();
        java.util.Set<String> activePendingThumbKeys = new java.util.HashSet<>();

        DbDeadlineSupport.applyToEntityManager(
                entityManager, deadlineNanos, nanoTimeSupplier, RECONCILE_TIME_BUDGET_MS);
        List<String> outboxKeys = outboxRepository.findObjectKeysIn(candidateKeys);
        if (outboxKeys != null) {
            protectedKeys.addAll(outboxKeys);
        }

        if (assetRepository != null) {
            DbDeadlineSupport.applyToEntityManager(
                    entityManager, deadlineNanos, nanoTimeSupplier, RECONCILE_TIME_BUDGET_MS);
            List<Object[]> assetRefs = assetRepository.findKeyReferencesIn(candidateKeys);
            if (assetRefs != null) {
                for (Object[] row : assetRefs) {
                    String objKey = (String) row[0];
                    String thumbKey = (String) row[1];
                    String pendingConfirmedKey = (String) row[2];
                    String pendingThumbKey = (String) row[3];
                    AssetStatus status = (AssetStatus) row[4];

                    if (objKey != null && candidateKeys.contains(objKey)) {
                        protectedKeys.add(objKey);
                    }
                    if (thumbKey != null && candidateKeys.contains(thumbKey)) {
                        protectedKeys.add(thumbKey);
                    }
                    if (pendingConfirmedKey != null && candidateKeys.contains(pendingConfirmedKey)) {
                        protectedKeys.add(pendingConfirmedKey);
                    }
                    if (pendingThumbKey != null && candidateKeys.contains(pendingThumbKey)) {
                        if (status != AssetStatus.ACTIVE) {
                            // PENDING 승격 중인 이미지 썸네일은 보호한다.
                            protectedKeys.add(pendingThumbKey);
                        } else if (!protectedKeys.contains(pendingThumbKey)) {
                            // ACTIVE 자산의 비동기 썸네일은 안전망 outbox가 1건 이상 살아 있을 때만 연결 가능하다.
                            // 동일 REPEATABLE READ 스냅샷에서 outbox 행이 0건이면 영구 연결 불가(abandoned) 상태다.
                            activePendingThumbKeys.add(pendingThumbKey);
                        }
                    }
                }
            }
        }

        if (turnAttachmentRepository != null) {
            DbDeadlineSupport.applyToEntityManager(
                    entityManager, deadlineNanos, nanoTimeSupplier, RECONCILE_TIME_BUDGET_MS);
            List<Object[]> turnRefs = turnAttachmentRepository.findKeyReferencesIn(candidateKeys);
            if (turnRefs != null) {
                for (Object[] row : turnRefs) {
                    String objKey = (String) row[0];
                    String thumbKey = (String) row[1];
                    if (objKey != null && candidateKeys.contains(objKey)) {
                        protectedKeys.add(objKey);
                    }
                    if (thumbKey != null && candidateKeys.contains(thumbKey)) {
                        protectedKeys.add(thumbKey);
                    }
                }
            }
        }

        activePendingThumbKeys.removeAll(protectedKeys);
        return new PageSnapshotResult(protectedKeys, activePendingThumbKeys);
    }

    public static boolean isConfirmedObjectKey(String objectKey) {
        return objectKey != null && CONFIRMED_OBJECT_KEY_PATTERN.matcher(objectKey).matches();
    }

    public static boolean isContinuouslyReconcilableKey(String objectKey) {
        return objectKey != null
                && (CONFIRMED_OBJECT_KEY_PATTERN.matcher(objectKey).matches()
                        || TRACKED_THUMBNAIL_KEY_PATTERN.matcher(objectKey).matches());
    }

    private void processItems(List<StorageCleanupOutbox> items) {
        processItems(items, Long.MAX_VALUE, null);
    }

    private int processItems(List<StorageCleanupOutbox> items, long deadlineNanos,
                             java.util.function.LongSupplier nanoTimeSupplier) {
        int processed = 0;
        for (StorageCleanupOutbox item : items) {
            if (nanoTimeSupplier != null && nanoTimeSupplier.getAsLong() >= deadlineNanos) {
                log.info("[CleanupOutbox] 시간 예산 도달로 잔여 outbox 정리를 다음 주기로 이월 - processed: {}", processed);
                break;
            }
            Long id = item.getId();
            if (id == null) {
                continue;
            }
            String token = UUID.randomUUID().toString();
            if (DbDeadlineSupport.isExpired(deadlineNanos, nanoTimeSupplier)) {
                break;
            }
            Boolean claimed;
            try {
                claimed = executeRequiresNewUntil(() -> {
                    boolean activeInAssets = false;
                    if (assetRepository != null) {
                        activeInAssets = assetRepository.existsByStatusAndObjectKey(AssetStatus.ACTIVE, item.getObjectKey());
                        if (!activeInAssets) {
                            applyDbDeadline(deadlineNanos, nanoTimeSupplier);
                            activeInAssets = assetRepository.existsByStatusAndThumbnailObjectKey(
                                    AssetStatus.ACTIVE, item.getObjectKey());
                        }
                    }
                    boolean activeInTurnAttachments = false;
                    if (turnAttachmentRepository != null) {
                        applyDbDeadline(deadlineNanos, nanoTimeSupplier);
                        activeInTurnAttachments = turnAttachmentRepository.existsByObjectKeyOrThumbnailObjectKey(
                                item.getObjectKey(), item.getObjectKey());
                    }
                    DbDeadlineSupport.applyToEntityManager(
                            entityManager, deadlineNanos, nanoTimeSupplier, RECONCILE_TIME_BUDGET_MS);
                    if (activeInAssets || activeInTurnAttachments) {
                        outboxRepository.deleteAllByIdInBatch(List.of(id));
                        return false;
                    }
                    LocalDateTime now = LocalDateTime.now();
                    return outboxRepository.claimIfDue(id, token, now, now.plusSeconds(CLAIM_SECONDS)) > 0;
                }, deadlineNanos, nanoTimeSupplier);
            } catch (RuntimeException failure) {
                if (DbDeadlineSupport.isBudgetExhaustion(failure, deadlineNanos, nanoTimeSupplier)) {
                    break;
                }
                throw failure;
            }
            if (!Boolean.TRUE.equals(claimed)) {
                continue;
            }
            processed++;
            try (var gcsScope = GcsDeadlineContext.scope(deadlineNanos, nanoTimeSupplier)) {
                if (item.getGeneration() != null) {
                    gcsService.deleteFile(item.getObjectKey(), item.getGeneration());
                } else {
                    gcsService.deleteFile(item.getObjectKey());
                }
                if (DbDeadlineSupport.isExpired(deadlineNanos, nanoTimeSupplier)) {
                    log.info("[CleanupOutbox] GCS 삭제 직후 단계 예산 소진으로 outbox 완료 행 제거 이월(재실행 멱등) - id: {}", id);
                    break;
                }
                executeRequiresNewUntil(() -> {
                    int deleted = outboxRepository.deleteIfOwned(id, token);
                    if (deleted > 0 && assetRepository != null) {
                        applyDbDeadline(deadlineNanos, nanoTimeSupplier);
                        if (!outboxRepository.existsByObjectKey(item.getObjectKey())) {
                            DbDeadlineSupport.applyToEntityManager(
                                    entityManager, deadlineNanos, nanoTimeSupplier, RECONCILE_TIME_BUDGET_MS);
                            assetRepository.clearAbandonedActivePendingThumbnail(item.getObjectKey());
                        }
                    }
                    return deleted > 0;
                }, deadlineNanos, nanoTimeSupplier);
            } catch (Exception e) {
                log.warn("[CleanupOutbox] GCS 객체 삭제 실패 (재시도 예약) - id: {}, key: {}, error: {}",
                        id, item.getObjectKey(), e.getMessage());
                if (DbDeadlineSupport.isExpired(deadlineNanos, nanoTimeSupplier)
                        || DbDeadlineSupport.isBudgetExhaustion(e, deadlineNanos, nanoTimeSupplier)) {
                    log.info("[CleanupOutbox] 단계 예산 소진으로 실패 기록 DB 쓰기 생략 (claimed_until TTL 만료 후 자동 재시도) - id: {}", id);
                    break;
                }
                String truncated = e.getMessage() != null && e.getMessage().length() > 500
                        ? e.getMessage().substring(0, 500)
                        : e.getMessage();
                try {
                    executeRequiresNewUntil(() -> {
                        LocalDateTime now = LocalDateTime.now();
                        return outboxRepository.recordFailureIfOwned(
                                id, token, truncated, now.plusSeconds(RETRY_DELAY_SECONDS), now) > 0;
                    }, deadlineNanos, nanoTimeSupplier);
                } catch (Exception recordEx) {
                    log.warn("[CleanupOutbox] 실패 기록 DB 갱신 예산 초과 (claimed_until TTL 만료 후 자동 재시도) - id: {}, error: {}",
                            id, recordEx.getMessage());
                    break;
                }
            }
        }
        return processed;
    }

    private <T> T executeRequiresNew(java.util.function.Supplier<T> work) {
        return executeRequiresNewUntil(work, Long.MAX_VALUE, null);
    }

    private <T> T executeRequiresNewUntil(java.util.function.Supplier<T> work,
                                          long deadlineNanos,
                                          java.util.function.LongSupplier nanoTimeSupplier) {
        if (DbDeadlineSupport.isBounded(deadlineNanos)) {
            DbDeadlineSupport.requireRemainingMs(
                    deadlineNanos, nanoTimeSupplier, RECONCILE_TIME_BUDGET_MS);
        }
        if (transactionManager != null) {
            TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
            requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return requiresNew.execute(status -> {
                if (DbDeadlineSupport.isBounded(deadlineNanos)) {
                    DbDeadlineSupport.applyToEntityManager(
                            entityManager, deadlineNanos, nanoTimeSupplier, RECONCILE_TIME_BUDGET_MS);
                }
                return work.get();
            });
        }
        return work.get();
    }

    private <T> T executeRepeatableReadReadOnlyUntil(java.util.function.Supplier<T> work,
                                                     long deadlineNanos,
                                                     java.util.function.LongSupplier nanoTimeSupplier) {
        if (DbDeadlineSupport.isBounded(deadlineNanos)) {
            DbDeadlineSupport.requireRemainingMs(
                    deadlineNanos, nanoTimeSupplier, RECONCILE_TIME_BUDGET_MS);
        }
        if (transactionManager != null) {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            template.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            template.setReadOnly(true);
            return template.execute(status -> {
                if (DbDeadlineSupport.isBounded(deadlineNanos)) {
                    DbDeadlineSupport.applyToEntityManager(
                            entityManager, deadlineNanos, nanoTimeSupplier, RECONCILE_TIME_BUDGET_MS);
                }
                return work.get();
            });
        }
        return work.get();
    }
}
