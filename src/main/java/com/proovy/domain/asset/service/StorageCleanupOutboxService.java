package com.proovy.domain.asset.service;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.entity.StorageCleanupOutbox;
import com.proovy.domain.asset.entity.StorageReconcileState;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.repository.StorageCleanupOutboxRepository;
import com.proovy.domain.asset.repository.StorageReconcileStateRepository;
import com.proovy.domain.conversation.repository.TurnAttachmentRepository;
import com.proovy.global.infra.gcs.GcsService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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
public class StorageCleanupOutboxService {

    private static final int CLAIM_SECONDS = 120;
    private static final int RETRY_DELAY_SECONDS = 60;
    static final String ORPHAN_RECONCILER_NAME = "orphan_storage_reconciler";
    private static final String RECONCILE_PREFIX = "users/";
    static final int RECONCILE_PAGE_SIZE = 200;
    static final int RECONCILE_MAX_PAGES_PER_RUN = 5;
    static final long RECONCILE_TIME_BUDGET_MS = 15_000L;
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
        LocalDateTime now = LocalDateTime.now();
        List<StorageCleanupOutbox> due = outboxRepository.findDueItems(now);
        if (due.isEmpty()) {
            return 0;
        }
        return processItems(due, deadlineNanos, nanoTimeSupplier);
    }

    private record PageSnapshotResult(
            java.util.Set<String> protectedKeys,
            java.util.Set<String> abandonedActivePendingThumbKeys) {
    }

    /**
     * 버킷(GCS) 실물 객체와 DB(Asset·TurnAttachment·Outbox)를 bounded paging + 배치 조회로 지속 대조하여,
     * 마지막 outbox sweep 이후 뒤늦게 도착한 신규 tracked 승격 원본(/confirmed/)·tracked 썸네일(_t2_thumb.jpg)
     * 고아 객체를 generation-match 삭제로 발견·수거한다.
     *
     * 페이지 커서는 {@code storage_reconcile_state} 테이블에 영속화되어 인스턴스 재기동·scale-to-zero 이후에도
     * 첫 페이지만 반복 스캔하지 않고 마지막 완료 페이지 다음부터 이어 스캔한다.
     *
     * 구 배포본 바이너리가 DB 선행 기록 없이 쓰는 레거시 썸네일(_thumb.jpg)과 클라이언트 staging(/assets/)은
     * 스캔 범위에서 원천 제외(fail-closed)하므로 구/신 바이너리 혼재 롤링 배포에서도 오삭제하지 않는다.
     */
    public void reconcileOrphanStorageObjects() {
        reconcileOrphanStorageObjects(RECONCILE_MAX_PAGES_PER_RUN, RECONCILE_TIME_BUDGET_MS, System::nanoTime);
    }

    public void reconcileOrphanStorageObjects(int maxPages, long timeBudgetMs) {
        reconcileOrphanStorageObjects(maxPages, timeBudgetMs, System::nanoTime);
    }

    void reconcileOrphanStorageObjects(long timeBudgetMs) {
        reconcileOrphanStorageObjects(RECONCILE_MAX_PAGES_PER_RUN, timeBudgetMs, System::nanoTime);
    }

    void reconcileOrphanStorageObjects(long timeBudgetMs, java.util.function.LongSupplier nanoTimeSupplier) {
        reconcileOrphanStorageObjects(RECONCILE_MAX_PAGES_PER_RUN, timeBudgetMs, nanoTimeSupplier);
    }

    void reconcileOrphanStorageObjects(int maxPages, long timeBudgetMs,
                                       java.util.function.LongSupplier nanoTimeSupplier) {
        int boundedMaxPages = Math.max(1, maxPages);
        long boundedBudgetMs = Math.max(1L, timeBudgetMs);
        long deadlineNanos = nanoTimeSupplier.getAsLong() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(boundedBudgetMs);
        String pageToken = loadReconcileCursor();
        int pagesScanned = 0;

        while (pagesScanned < boundedMaxPages && nanoTimeSupplier.getAsLong() < deadlineNanos) {
            GcsService.ListedBlobPage page;
            try {
                page = gcsService.listObjectsPage(RECONCILE_PREFIX, pageToken, RECONCILE_PAGE_SIZE);
                if (page == null) {
                    if (pageToken == null) {
                        List<GcsService.ListedBlob> fallback = gcsService.listObjects(RECONCILE_PREFIX);
                        page = new GcsService.ListedBlobPage(fallback != null ? fallback : List.of(), null);
                    } else {
                        saveReconcileCursor(null, true);
                        break;
                    }
                }
            } catch (Exception e) {
                if (pageToken != null) {
                    log.warn("[CleanupReconcile] GCS 페이지 커서 조회 실패 - 다음 주기에서 처음부터 재스캔하도록 DB 커서 초기화: {}",
                            e.getMessage());
                    saveReconcileCursor(null, false);
                } else {
                    log.warn("[CleanupReconcile] GCS 페이지 목록 조회 실패 (다음 주기 재시도): {}", e.getMessage());
                }
                return;
            }

            pagesScanned++;
            List<GcsService.ListedBlob> blobs = page.blobs();
            boolean pageCompleted = true;
            if (blobs != null && !blobs.isEmpty()) {
                pageCompleted = reconcilePageBlobs(blobs, deadlineNanos, nanoTimeSupplier);
            }
            if (!pageCompleted) {
                // 현재 페이지 처리 중 시간 예산에 도달하면 DB 커서를 넘기지 않아 다음 주기가 잔여 후보를 이어 처리한다.
                break;
            }

            String nextToken = (page.nextPageToken() != null && !page.nextPageToken().isBlank())
                    ? page.nextPageToken()
                    : null;
            saveReconcileCursor(nextToken, nextToken == null);
            if (nextToken == null) {
                break;
            }
            pageToken = nextToken;
        }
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

    private void saveReconcileCursor(String nextToken, boolean completed) {
        if (reconcileStateRepository == null) {
            return;
        }
        String normalized = (nextToken != null && !nextToken.isBlank()) ? nextToken : null;
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime completedAt = completed ? now : null;
        executeRequiresNew(() -> reconcileStateRepository.upsertCursor(
                ORPHAN_RECONCILER_NAME, RECONCILE_PREFIX, normalized, now, completedAt));
    }

    private boolean reconcilePageBlobs(List<GcsService.ListedBlob> blobs, long deadlineNanos,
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
            return true;
        }

        // 페이지 전체 후보를 단일 REPEATABLE READ 스냅샷 + 3회 배치 IN 조회로 일괄 판정한다.
        PageSnapshotResult snapshot = executeRepeatableReadReadOnly(() -> lookupProtectedKeysInBatch(candidateKeys));
        java.util.Set<String> protectedKeys = snapshot != null ? snapshot.protectedKeys() : java.util.Set.of();
        java.util.Set<String> abandonedPendingKeys = snapshot != null
                ? snapshot.abandonedActivePendingThumbKeys()
                : java.util.Set.of();

        for (GcsService.ListedBlob blob : candidates) {
            String key = blob.objectKey();
            if (protectedKeys.contains(key)) {
                continue;
            }
            if (nanoTimeSupplier.getAsLong() >= deadlineNanos) {
                log.info("[CleanupReconcile] 시간 예산 도달로 페이지 나머지 후보 수거를 다음 주기로 이월");
                return false;
            }
            try {
                if (blob.generation() != null) {
                    gcsService.deleteFile(key, blob.generation());
                } else {
                    gcsService.deleteFile(key);
                }
                log.info("[CleanupReconcile] 미참조 고아 GCS 객체 수거 완료 - key: {}, generation: {}",
                        key, blob.generation());
            } catch (Exception e) {
                log.warn("[CleanupReconcile] 미참조 고아 GCS 객체 삭제 실패 (outbox 이월) - key: {}, generation: {}, error: {}",
                        key, blob.generation(), e.getMessage());
                enqueueRequiresNew(key, blob.generation(), LocalDateTime.now().plusSeconds(RETRY_DELAY_SECONDS));
            }
            if (abandonedPendingKeys.contains(key) && assetRepository != null) {
                executeRequiresNew(() -> assetRepository.clearAbandonedActivePendingThumbnail(key));
            }
        }
        return true;
    }

    private PageSnapshotResult lookupProtectedKeysInBatch(java.util.Set<String> candidateKeys) {
        java.util.Set<String> protectedKeys = new java.util.HashSet<>();
        java.util.Set<String> activePendingThumbKeys = new java.util.HashSet<>();

        List<String> outboxKeys = outboxRepository.findObjectKeysIn(candidateKeys);
        if (outboxKeys != null) {
            protectedKeys.addAll(outboxKeys);
        }

        if (assetRepository != null) {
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
            Boolean claimed = executeRequiresNew(() -> {
                boolean activeInAssets = assetRepository != null
                        && (assetRepository.existsByStatusAndObjectKey(AssetStatus.ACTIVE, item.getObjectKey())
                                || assetRepository.existsByStatusAndThumbnailObjectKey(AssetStatus.ACTIVE, item.getObjectKey()));
                boolean activeInTurnAttachments = turnAttachmentRepository != null
                        && turnAttachmentRepository.existsByObjectKeyOrThumbnailObjectKey(item.getObjectKey(), item.getObjectKey());
                if (activeInAssets || activeInTurnAttachments) {
                    // 이미 ACTIVE 자산 또는 TurnAttachment에 연결 완료된 키는 안전망 outbox에서 제거하고 GCS 삭제하지 않는다.
                    outboxRepository.deleteById(id);
                    return false;
                }
                LocalDateTime now = LocalDateTime.now();
                return outboxRepository.claimIfDue(id, token, now, now.plusSeconds(CLAIM_SECONDS)) > 0;
            });
            if (!Boolean.TRUE.equals(claimed)) {
                continue;
            }
            processed++;
            try {
                if (item.getGeneration() != null) {
                    gcsService.deleteFile(item.getObjectKey(), item.getGeneration());
                } else {
                    gcsService.deleteFile(item.getObjectKey());
                }
                executeRequiresNew(() -> {
                    int deleted = outboxRepository.deleteIfOwned(id, token);
                    if (deleted > 0 && assetRepository != null && !outboxRepository.existsByObjectKey(item.getObjectKey())) {
                        // 해당 키의 안전망 outbox가 모두 소진되면 영구 연결 불가 시도의 pending 표식도 원자적으로 해제한다.
                        assetRepository.clearAbandonedActivePendingThumbnail(item.getObjectKey());
                    }
                    return deleted > 0;
                });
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
        return processed;
    }

    private <T> T executeRequiresNew(java.util.function.Supplier<T> work) {
        if (transactionManager != null) {
            TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
            requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return requiresNew.execute(status -> work.get());
        }
        return work.get();
    }

    private <T> T executeRepeatableReadReadOnly(java.util.function.Supplier<T> work) {
        if (transactionManager != null) {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            template.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            template.setReadOnly(true);
            return template.execute(status -> work.get());
        }
        return work.get();
    }
}
