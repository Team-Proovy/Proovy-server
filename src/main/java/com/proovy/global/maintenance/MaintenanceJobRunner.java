package com.proovy.global.maintenance;

import com.proovy.domain.asset.index.AssetIndexCoordinationService;
import com.proovy.domain.asset.index.AssetIndexWorker;
import com.proovy.domain.asset.service.AssetsService;
import com.proovy.domain.credit.service.CreditBalanceService;
import com.proovy.domain.run.dispatch.RunRuntimeCleanupService;
import com.proovy.domain.user.service.SubscriptionService;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * 공개 웹 서버를 띄우지 않고({@code spring.main.web-application-type=none}) 단일 배치 실행 후
 * 즉시 종료({@code Exit 0})하는 Cloud Run Job 전용 유지보수 진입점.
 *
 * <p>저빈도 청소·영속 썸네일 재개·OCR 타임아웃·구독 전환/갱신·일일 크레딧 잔여 만료 안전 스윕·
 * 영속 Brain 런타임 정리·V12 예약 메타데이터 보존 정리를 담당하며, 공개 Server HTTP 엔드포인트를 깨우거나
 * 3분 deadline의 긴급 run 디스패치 용도로 혼용하지 않는다.
 */
@Slf4j
@Component
@Profile("maintenance-job")
@DependsOn("brainRunClient")
@ConditionalOnProperty(
        prefix = "proovy.maintenance.job",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false)
@EnableConfigurationProperties(MaintenanceJobProperties.class)
public class MaintenanceJobRunner implements ApplicationRunner, ExitCodeGenerator {

    private final AssetsService assetsService;
    private final ThumbnailService thumbnailService;
    private final SubscriptionService subscriptionService;
    private final CreditBalanceService creditBalanceService;
    private final RunDispatchReservationRetentionService reservationRetentionService;
    private final RunRuntimeCleanupService runtimeCleanupService;
    private final AssetIndexCoordinationService assetIndexCoordinationService;
    private final AssetIndexWorker assetIndexWorker;
    private final MaintenanceJobProperties properties;
    private final Clock clock;
    private final LongSupplier nanoTimeSupplier;

    private final AtomicInteger exitCode = new AtomicInteger(0);
    private final AtomicReference<MaintenanceRunReport> lastReport = new AtomicReference<>();

    @Autowired
    public MaintenanceJobRunner(AssetsService assetsService,
                                ThumbnailService thumbnailService,
                                SubscriptionService subscriptionService,
                                CreditBalanceService creditBalanceService,
                                RunDispatchReservationRetentionService reservationRetentionService,
                                RunRuntimeCleanupService runtimeCleanupService,
                                ObjectProvider<AssetIndexCoordinationService> assetIndexCoordinationServiceProvider,
                                ObjectProvider<AssetIndexWorker> assetIndexWorkerProvider,
                                MaintenanceJobProperties properties) {
        this(assetsService, thumbnailService, subscriptionService, creditBalanceService,
                reservationRetentionService, runtimeCleanupService,
                assetIndexCoordinationServiceProvider != null ? assetIndexCoordinationServiceProvider.getIfAvailable() : null,
                assetIndexWorkerProvider != null ? assetIndexWorkerProvider.getIfAvailable() : null,
                properties, Clock.systemUTC(), System::nanoTime);
    }

    MaintenanceJobRunner(AssetsService assetsService,
                         ThumbnailService thumbnailService,
                         SubscriptionService subscriptionService,
                         CreditBalanceService creditBalanceService,
                         RunDispatchReservationRetentionService reservationRetentionService,
                         RunRuntimeCleanupService runtimeCleanupService,
                         MaintenanceJobProperties properties,
                         Clock clock,
                         LongSupplier nanoTimeSupplier) {
        this(assetsService, thumbnailService, subscriptionService, creditBalanceService,
                reservationRetentionService, runtimeCleanupService,
                null, null, properties, clock, nanoTimeSupplier);
    }

    MaintenanceJobRunner(AssetsService assetsService,
                         ThumbnailService thumbnailService,
                         SubscriptionService subscriptionService,
                         CreditBalanceService creditBalanceService,
                         RunDispatchReservationRetentionService reservationRetentionService,
                         RunRuntimeCleanupService runtimeCleanupService,
                         AssetIndexCoordinationService assetIndexCoordinationService,
                         AssetIndexWorker assetIndexWorker,
                         MaintenanceJobProperties properties,
                         Clock clock,
                         LongSupplier nanoTimeSupplier) {
        this.assetsService = assetsService;
        this.thumbnailService = thumbnailService;
        this.subscriptionService = subscriptionService;
        this.creditBalanceService = creditBalanceService;
        this.reservationRetentionService = reservationRetentionService;
        this.runtimeCleanupService = runtimeCleanupService;
        this.assetIndexCoordinationService = assetIndexCoordinationService;
        this.assetIndexWorker = assetIndexWorker;
        this.properties = properties;
        if (properties != null) {
            properties.validateAssetIndexBudgets();
        }
        this.clock = clock;
        this.nanoTimeSupplier = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
    }

    public record MaintenanceRunReport(
            int exitCode,
            long durationMs,
            int thumbnailJobsProcessed,
            int runtimeCleanupsCompleted,
            int assetIndexRevokesCompleted,
            int assetIndexBatchesProcessed,
            int planTransitionsProcessed,
            int autoRenewalsProcessed,
            int dailyCreditsReset,
            int reservationsPruned,
            List<String> completedSteps,
            List<String> deferredSteps,
            List<String> skippedSteps,
            List<String> failedSteps) {
    }

    @Override
    public void run(ApplicationArguments args) {
        MaintenanceRunReport report = executeMaintenancePass();
        lastReport.set(report);
        exitCode.set(report.exitCode());
    }

    /**
     * 전체 유지보수 단계를 단일 절대 시간 예산과 배치 상한 내에서 멱등 실행하고 결과 리포트를 반환한다.
     */
    public MaintenanceRunReport executeMaintenancePass() {
        long startNanos = nanoTimeSupplier.getAsLong();
        long totalBudgetMs = Math.max(1L, properties.getTotalTimeBudgetMs());
        long overallDeadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(totalBudgetMs);

        List<String> completedSteps = new ArrayList<>();
        List<String> deferredSteps = new ArrayList<>();
        List<String> skippedSteps = new ArrayList<>();
        List<String> failedSteps = new ArrayList<>();

        int thumbnailJobsProcessed = 0;
        int assetIndexRevokesCompleted = 0;
        int assetIndexBatchesProcessed = 0;
        int planTransitionsProcessed = 0;
        int autoRenewalsProcessed = 0;
        int dailyCreditsReset = 0;
        int reservationsPruned = 0;

        log.info("[MaintenanceJob] 단일 유지보수 실행 시작 - totalBudgetMs={}, storageBatchSize={}, reconcileMaxPages={}, thumbnailMaxJobs={}",
                totalBudgetMs, properties.getStorageBatchSize(), properties.getReconcileMaxPages(), properties.getThumbnailMaxJobs());

        // 1. 중단된 비동기 PDF 썸네일 영속 작업 재개 (OCR 타임아웃 스윕보다 먼저 실행해 정상 완료 건 보호)
        long thumbBudget = remainingBudgetMs(overallDeadlineNanos, properties.getThumbnailTimeBudgetMs());
        if (thumbBudget > 0) {
            long stageStart = nanoTimeSupplier.getAsLong();
            try {
                ThumbnailService.ThumbnailBatchResult res = thumbnailService.processDueThumbnailJobsBounded(
                        properties.getThumbnailMaxJobs(), thumbBudget, nanoTimeSupplier);
                thumbnailJobsProcessed = res != null ? res.processed() : 0;
                completedSteps.add("thumbnail-jobs");
                boolean overBudget = isStageOverBudget("thumbnail-jobs", stageStart, thumbBudget);
                if ((res != null && res.deferred()) || overBudget) {
                    deferredSteps.add("thumbnail-jobs");
                }
            } catch (Exception e) {
                failedSteps.add("thumbnail-jobs");
                log.error("[MaintenanceJob] 영속 썸네일 작업 재개 실패: {}", e.getMessage(), e);
            }
        } else {
            skippedSteps.add("thumbnail-jobs");
        }

        int runtimeCleanupsCompleted = drainRuntimeCleanups(
                overallDeadlineNanos, completedSteps, deferredSteps, skippedSteps, failedSteps);

        // 1b. Note Asset PDF 색인 revoke outbox 명시적 유한 드레인 (삭제 자산 tombstone 보장)
        if (assetIndexCoordinationService != null) {
            long revokeBudget = remainingBudgetMs(
                    overallDeadlineNanos, properties.getAssetIndexRevokeTimeBudgetMs());
            if (revokeBudget > 0) {
                long stageStart = nanoTimeSupplier.getAsLong();
                try {
                    AssetIndexCoordinationService.BoundedRevokeDrainResult res =
                            assetIndexCoordinationService.drainDueRevokesBounded(
                                    properties.getAssetIndexRevokeBatchSize(), revokeBudget, nanoTimeSupplier);
                    assetIndexRevokesCompleted = res != null ? res.completed() : 0;
                    completedSteps.add("asset-index-revokes");
                    boolean overBudget = isStageOverBudget("asset-index-revokes", stageStart, revokeBudget);
                    if ((res != null && res.deferred()) || overBudget) {
                        deferredSteps.add("asset-index-revokes");
                    }
                } catch (Exception e) {
                    failedSteps.add("asset-index-revokes");
                    log.error("[MaintenanceJob] PDF 색인 revoke outbox 드레인 실패: {}", e.getMessage(), e);
                }
            } else {
                skippedSteps.add("asset-index-revokes");
            }
        }

        // 1c. Note Asset PDF 색인 작업 zero-scale 영속 폴백 드레인 (서비스 인스턴스 0개 구간에서도 재개·재시도·완료 보장)
        if (assetIndexWorker != null) {
            long indexBudget = remainingBudgetMs(overallDeadlineNanos, properties.getAssetIndexTimeBudgetMs());
            if (indexBudget > 0) {
                long stageStart = nanoTimeSupplier.getAsLong();
                try {
                    AssetIndexWorker.BoundedIndexDrainResult res =
                            assetIndexWorker.drainDueIndexBatchesBounded(
                                    properties.getAssetIndexMaxBatches(),
                                    indexBudget,
                                    properties.getAssetIndexMinBatchStartBudgetMs(),
                                    properties.getAssetIndexCommitReserveMs(),
                                    properties.getAssetIndexBudgetDeferDelayMs(),
                                    nanoTimeSupplier);
                    assetIndexBatchesProcessed = res != null ? res.batchesProcessed() : 0;
                    completedSteps.add("asset-index-jobs");
                    boolean overBudget = isStageOverBudget("asset-index-jobs", stageStart, indexBudget);
                    if ((res != null && res.deferred()) || overBudget) {
                        deferredSteps.add("asset-index-jobs");
                    }
                } catch (Exception e) {
                    failedSteps.add("asset-index-jobs");
                    log.error("[MaintenanceJob] PDF 색인 작업 폴백 드레인 실패: {}", e.getMessage(), e);
                }
            } else {
                skippedSteps.add("asset-index-jobs");
            }
        }

        // 2. 업로드 실패·만료 PENDING·staging·미귀속 턴 첨부·outbox·영속 커서 고아 GCS 대조 (단일 절대 예산 공유)
        long storageBudget = remainingBudgetMs(overallDeadlineNanos, properties.getReconcileTimeBudgetMs());
        if (storageBudget > 0) {
            long stageStart = nanoTimeSupplier.getAsLong();
            try {
                AssetsService.BoundedMaintenanceResult res = assetsService.cleanupFailedUploadAssetsBounded(
                        properties.getReconcileMaxPages(),
                        properties.getStorageBatchSize(),
                        storageBudget,
                        nanoTimeSupplier);
                completedSteps.add("storage-cleanup-and-reconcile");
                boolean overBudget = isStageOverBudget("storage-cleanup-and-reconcile", stageStart, storageBudget);
                if ((res != null && res.deferred()) || overBudget) {
                    deferredSteps.add("storage-cleanup-and-reconcile");
                }
            } catch (Exception e) {
                failedSteps.add("storage-cleanup-and-reconcile");
                log.error("[MaintenanceJob] 스토리지 정리 및 고아 GCS 대조 실패: {}", e.getMessage(), e);
            }
        } else {
            skippedSteps.add("storage-cleanup-and-reconcile");
        }

        // 3. OCR 타임아웃 실패 전이 (배치 단위 + 절대 시간 예산)
        long ocrBudget = remainingBudgetMs(overallDeadlineNanos, properties.getOcrTimeBudgetMs());
        if (ocrBudget > 0) {
            long stageStart = nanoTimeSupplier.getAsLong();
            try {
                AssetsService.BoundedMaintenanceResult res = assetsService.markTimedOutOcrAsFailed(
                        properties.getOcrBatchSize(), ocrBudget, nanoTimeSupplier);
                completedSteps.add("ocr-timeout");
                boolean overBudget = isStageOverBudget("ocr-timeout", stageStart, ocrBudget);
                if ((res != null && res.deferred()) || overBudget) {
                    deferredSteps.add("ocr-timeout");
                }
            } catch (Exception e) {
                failedSteps.add("ocr-timeout");
                log.error("[MaintenanceJob] OCR 타임아웃 스윕 실패: {}", e.getMessage(), e);
            }
        } else {
            skippedSteps.add("ocr-timeout");
        }

        // 4. 예약 플랜 전환 배치 수렴
        long transitionBudget = remainingBudgetMs(overallDeadlineNanos, properties.getSubscriptionTimeBudgetMs());
        if (transitionBudget > 0) {
            long stageStart = nanoTimeSupplier.getAsLong();
            try {
                planTransitionsProcessed = subscriptionService.processDuePlanTransitions(
                        transitionBudget, properties.getSubscriptionMaxBatches());
                completedSteps.add("subscription-plan-transitions");
                if (isStageOverBudget("subscription-plan-transitions", stageStart, transitionBudget)) {
                    deferredSteps.add("subscription-plan-transitions");
                }
            } catch (Exception e) {
                failedSteps.add("subscription-plan-transitions");
                log.error("[MaintenanceJob] 예약 플랜 전환 배치 실패: {}", e.getMessage(), e);
            }
        } else {
            skippedSteps.add("subscription-plan-transitions");
        }

        // 5. 자동 갱신 배치 수렴
        long autoRenewBudget = remainingBudgetMs(overallDeadlineNanos, properties.getSubscriptionTimeBudgetMs());
        if (autoRenewBudget > 0) {
            long stageStart = nanoTimeSupplier.getAsLong();
            try {
                autoRenewalsProcessed = subscriptionService.processAutoRenewals(
                        autoRenewBudget, properties.getSubscriptionMaxBatches());
                completedSteps.add("subscription-auto-renewals");
                if (isStageOverBudget("subscription-auto-renewals", stageStart, autoRenewBudget)) {
                    deferredSteps.add("subscription-auto-renewals");
                }
            } catch (Exception e) {
                failedSteps.add("subscription-auto-renewals");
                log.error("[MaintenanceJob] 구독 자동 갱신 배치 실패: {}", e.getMessage(), e);
            }
        } else {
            skippedSteps.add("subscription-auto-renewals");
        }

        // 6. 일일 크레딧 잔여 만료 안전 스윕 (조회·차감 시 지연 초기화가 1차 경로, 미접속 계정 잔여 정리)
        long creditBudget = remainingBudgetMs(overallDeadlineNanos, properties.getDailyCreditSweepTimeBudgetMs());
        if (creditBudget > 0) {
            long stageStart = nanoTimeSupplier.getAsLong();
            try {
                dailyCreditsReset = creditBalanceService.resetExpiredDailyCredits(creditBudget);
                completedSteps.add("daily-credit-safety-sweep");
                if (isStageOverBudget("daily-credit-safety-sweep", stageStart, creditBudget)) {
                    deferredSteps.add("daily-credit-safety-sweep");
                }
            } catch (Exception e) {
                failedSteps.add("daily-credit-safety-sweep");
                log.error("[MaintenanceJob] 일일 크레딧 잔여 만료 스윕 실패: {}", e.getMessage(), e);
            }
        } else {
            skippedSteps.add("daily-credit-safety-sweep");
        }

        // 7. V12 run_dispatch_reservations 만료 CLOSED / 종결 COMMITTED 메타데이터 bounded 보존 정리
        if (reservationRetentionService != null) {
            long retentionBudget = remainingBudgetMs(
                    overallDeadlineNanos, properties.getReservationRetentionTimeBudgetMs());
            if (retentionBudget > 0) {
                long stageStart = nanoTimeSupplier.getAsLong();
                try {
                    RunDispatchReservationRetentionService.RetentionPruneResult res =
                            reservationRetentionService.pruneExpiredReservations(
                                    Duration.ofHours(Math.max(1L, properties.getReservationClosedRetentionHours())),
                                    Duration.ofHours(Math.max(1L, properties.getReservationCommittedRetentionHours())),
                                    properties.getReservationRetentionBatchSize(),
                                    properties.getReservationRetentionMaxBatches(),
                                    retentionBudget,
                                    nanoTimeSupplier);
                    reservationsPruned = res != null ? res.deleted() : 0;
                    if (res != null && !res.tablePresent()) {
                        skippedSteps.add("dispatch-reservation-retention");
                    } else {
                        completedSteps.add("dispatch-reservation-retention");
                        boolean overBudget = isStageOverBudget(
                                "dispatch-reservation-retention", stageStart, retentionBudget);
                        if ((res != null && res.deferred()) || overBudget) {
                            deferredSteps.add("dispatch-reservation-retention");
                        }
                    }
                } catch (Exception e) {
                    failedSteps.add("dispatch-reservation-retention");
                    log.error("[MaintenanceJob] V12 예약 메타데이터 보존 정리 실패: {}", e.getMessage(), e);
                }
            } else {
                skippedSteps.add("dispatch-reservation-retention");
            }
        }

        long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nanoTimeSupplier.getAsLong() - startNanos));
        int code = failedSteps.isEmpty() ? 0 : 1;
        MaintenanceRunReport report = new MaintenanceRunReport(
                code,
                durationMs,
                thumbnailJobsProcessed,
                runtimeCleanupsCompleted,
                assetIndexRevokesCompleted,
                assetIndexBatchesProcessed,
                planTransitionsProcessed,
                autoRenewalsProcessed,
                dailyCreditsReset,
                reservationsPruned,
                List.copyOf(completedSteps),
                List.copyOf(deferredSteps),
                List.copyOf(skippedSteps),
                List.copyOf(failedSteps));
        lastReport.set(report);
        exitCode.set(code);

        log.info("[MaintenanceJob] 단일 유지보수 실행 종료 - exitCode={}, durationMs={}, runtimeCleanupsCompleted={}, assetIndexRevokesCompleted={}, assetIndexBatchesProcessed={}, completed={}, deferred={}, skipped={}, failed={}",
                code, durationMs, runtimeCleanupsCompleted, assetIndexRevokesCompleted, assetIndexBatchesProcessed,
                completedSteps, deferredSteps, skippedSteps, failedSteps);
        return report;
    }

    private int drainRuntimeCleanups(long overallDeadlineNanos, List<String> completedSteps,
                                     List<String> deferredSteps, List<String> skippedSteps, List<String> failedSteps) {
        String step = "run-runtime-cleanup";
        Instant wallStart = clock.instant();
        long stageStart = nanoTimeSupplier.getAsLong();
        long allowedNanos = Math.min(overallDeadlineNanos - stageStart,
                TimeUnit.MILLISECONDS.toNanos(properties.getRuntimeCleanupTimeBudgetMs()));
        if (allowedNanos <= 0L) {
            skippedSteps.add(step);
            return 0;
        }

        Instant deadline = wallStart.plusNanos(allowedNanos);
        try {
            int completed = runtimeCleanupService.drainDueCleanups(properties.getRuntimeCleanupBatchSize(), deadline);
            completedSteps.add(step);
            if (nanoTimeSupplier.getAsLong() - stageStart >= allowedNanos || !clock.instant().isBefore(deadline)) {
                deferredSteps.add(step);
            }
            return completed;
        } catch (Exception e) {
            failedSteps.add(step);
            log.error("[MaintenanceJob] Brain 런타임 정리 실패: {}", e.getMessage(), e);
            return 0;
        }
    }

    private boolean isStageOverBudget(String stepName, long stageStartNanos, long stageBudgetMs) {
        long elapsedNanos = nanoTimeSupplier.getAsLong() - stageStartNanos;
        long budgetNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, stageBudgetMs));
        if (elapsedNanos >= budgetNanos) {
            log.warn("[MaintenanceJob] 단계 시간 예산 도달/초과 감지 - step={}, elapsedMs={}, budgetMs={}",
                    stepName, TimeUnit.NANOSECONDS.toMillis(elapsedNanos), stageBudgetMs);
            return true;
        }
        return false;
    }

    private long remainingBudgetMs(long overallDeadlineNanos, long stepBudgetMs) {
        long remainingNanos = overallDeadlineNanos - nanoTimeSupplier.getAsLong();
        if (remainingNanos <= 0L) {
            return 0L;
        }
        long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
        return Math.min(Math.max(1L, stepBudgetMs), remainingMs);
    }

    public MaintenanceRunReport getLastReport() {
        return lastReport.get();
    }

    @Override
    public int getExitCode() {
        return exitCode.get();
    }
}
