package com.proovy.global.maintenance;

import com.proovy.domain.asset.service.AssetsService;
import com.proovy.domain.credit.service.CreditBalanceService;
import com.proovy.domain.user.service.SubscriptionService;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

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
 * <p>저빈도 청소·영속 썸네일 재개·OCR 타임아웃·구독 전환/갱신·일일 크레딧 잔여 만료 안전 스윕만 담당하며,
 * 공개 Server HTTP 엔드포인트를 깨우거나 3분 deadline의 긴급 run 디스패치 용도로 혼용하지 않는다.
 */
@Slf4j
@Component
@Profile("maintenance-job")
@EnableConfigurationProperties(MaintenanceJobProperties.class)
public class MaintenanceJobRunner implements ApplicationRunner, ExitCodeGenerator {

    private final AssetsService assetsService;
    private final ThumbnailService thumbnailService;
    private final SubscriptionService subscriptionService;
    private final CreditBalanceService creditBalanceService;
    private final MaintenanceJobProperties properties;
    private final LongSupplier nanoTimeSupplier;

    private final AtomicInteger exitCode = new AtomicInteger(0);
    private final AtomicReference<MaintenanceRunReport> lastReport = new AtomicReference<>();

    @Autowired
    public MaintenanceJobRunner(AssetsService assetsService,
                                ThumbnailService thumbnailService,
                                SubscriptionService subscriptionService,
                                CreditBalanceService creditBalanceService,
                                MaintenanceJobProperties properties) {
        this(assetsService, thumbnailService, subscriptionService, creditBalanceService, properties, System::nanoTime);
    }

    MaintenanceJobRunner(AssetsService assetsService,
                         ThumbnailService thumbnailService,
                         SubscriptionService subscriptionService,
                         CreditBalanceService creditBalanceService,
                         MaintenanceJobProperties properties,
                         LongSupplier nanoTimeSupplier) {
        this.assetsService = assetsService;
        this.thumbnailService = thumbnailService;
        this.subscriptionService = subscriptionService;
        this.creditBalanceService = creditBalanceService;
        this.properties = properties;
        this.nanoTimeSupplier = nanoTimeSupplier;
    }

    public record MaintenanceRunReport(
            int exitCode,
            long durationMs,
            int thumbnailJobsProcessed,
            int planTransitionsProcessed,
            int autoRenewalsProcessed,
            int dailyCreditsReset,
            List<String> completedSteps,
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
     * 전체 유지보수 단계를 bounded 시간 예산 내에서 멱등 실행하고 결과 리포트를 반환한다.
     */
    public MaintenanceRunReport executeMaintenancePass() {
        long startNanos = nanoTimeSupplier.getAsLong();
        long totalBudgetMs = Math.max(1L, properties.getTotalTimeBudgetMs());
        long overallDeadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(totalBudgetMs);

        List<String> completedSteps = new ArrayList<>();
        List<String> skippedSteps = new ArrayList<>();
        List<String> failedSteps = new ArrayList<>();

        int thumbnailJobsProcessed = 0;
        int planTransitionsProcessed = 0;
        int autoRenewalsProcessed = 0;
        int dailyCreditsReset = 0;

        log.info("[MaintenanceJob] 단일 유지보수 실행 시작 - totalBudgetMs={}, reconcileMaxPages={}, thumbnailMaxJobs={}",
                totalBudgetMs, properties.getReconcileMaxPages(), properties.getThumbnailMaxJobs());

        // 1. 중단된 비동기 PDF 썸네일 영속 작업 재개 (OCR 타임아웃 스윕보다 먼저 실행해 정상 완료 건 보호)
        long thumbBudget = remainingBudgetMs(overallDeadlineNanos, properties.getThumbnailTimeBudgetMs());
        if (thumbBudget > 0) {
            try {
                thumbnailJobsProcessed = thumbnailService.processDueThumbnailJobs(
                        properties.getThumbnailMaxJobs(), thumbBudget);
                completedSteps.add("thumbnail-jobs");
            } catch (Exception e) {
                failedSteps.add("thumbnail-jobs");
                log.error("[MaintenanceJob] 영속 썸네일 작업 재개 실패: {}", e.getMessage(), e);
            }
        } else {
            skippedSteps.add("thumbnail-jobs");
        }

        // 2. 업로드 실패·만료 PENDING·staging·미귀속 턴 첨부·outbox·영속 커서 고아 GCS 대조
        long reconcileBudget = remainingBudgetMs(overallDeadlineNanos, properties.getReconcileTimeBudgetMs());
        if (reconcileBudget > 0) {
            try {
                assetsService.cleanupFailedUploadAssets(properties.getReconcileMaxPages(), reconcileBudget);
                completedSteps.add("storage-cleanup-and-reconcile");
            } catch (Exception e) {
                failedSteps.add("storage-cleanup-and-reconcile");
                log.error("[MaintenanceJob] 스토리지 정리 및 고아 GCS 대조 실패: {}", e.getMessage(), e);
            }
        } else {
            skippedSteps.add("storage-cleanup-and-reconcile");
        }

        // 3. OCR 타임아웃 실패 전이
        if (remainingBudgetMs(overallDeadlineNanos, 1L) > 0) {
            try {
                assetsService.markTimedOutOcrAsFailed();
                completedSteps.add("ocr-timeout");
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
            try {
                planTransitionsProcessed = subscriptionService.processDuePlanTransitions(
                        transitionBudget, properties.getSubscriptionMaxBatches());
                completedSteps.add("subscription-plan-transitions");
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
            try {
                autoRenewalsProcessed = subscriptionService.processAutoRenewals(
                        autoRenewBudget, properties.getSubscriptionMaxBatches());
                completedSteps.add("subscription-auto-renewals");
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
            try {
                dailyCreditsReset = creditBalanceService.resetExpiredDailyCredits(creditBudget);
                completedSteps.add("daily-credit-safety-sweep");
            } catch (Exception e) {
                failedSteps.add("daily-credit-safety-sweep");
                log.error("[MaintenanceJob] 일일 크레딧 잔여 만료 스윕 실패: {}", e.getMessage(), e);
            }
        } else {
            skippedSteps.add("daily-credit-safety-sweep");
        }

        long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nanoTimeSupplier.getAsLong() - startNanos));
        int code = failedSteps.isEmpty() ? 0 : 1;
        MaintenanceRunReport report = new MaintenanceRunReport(
                code,
                durationMs,
                thumbnailJobsProcessed,
                planTransitionsProcessed,
                autoRenewalsProcessed,
                dailyCreditsReset,
                List.copyOf(completedSteps),
                List.copyOf(skippedSteps),
                List.copyOf(failedSteps));
        lastReport.set(report);
        exitCode.set(code);

        log.info("[MaintenanceJob] 단일 유지보수 실행 종료 - exitCode={}, durationMs={}, completed={}, skipped={}, failed={}",
                code, durationMs, completedSteps, skippedSteps, failedSteps);
        return report;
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
