package com.proovy.global.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.proovy.domain.asset.service.AssetsService;
import com.proovy.domain.credit.service.CreditBalanceService;
import com.proovy.domain.user.service.SubscriptionService;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class MaintenanceJobRunnerTest {

    @Test
    void runnerHonorsOverallTimeBudgetAndSkipsRemainingStepsWhenExhausted() {
        AssetsService assetsService = mock(AssetsService.class);
        ThumbnailService thumbnailService = mock(ThumbnailService.class);
        SubscriptionService subscriptionService = mock(SubscriptionService.class);
        CreditBalanceService creditBalanceService = mock(CreditBalanceService.class);

        MaintenanceJobProperties properties = new MaintenanceJobProperties();
        properties.setTotalTimeBudgetMs(50L);
        properties.setThumbnailTimeBudgetMs(50L);
        properties.setReconcileTimeBudgetMs(50L);

        AtomicLong clockNanos = new AtomicLong(1_000_000L);
        when(thumbnailService.processDueThumbnailJobs(anyInt(), anyLong())).thenAnswer(inv -> {
            // 첫 단계에서 전체 예산(50ms)을 모두 소비한 상황 시뮬레이션
            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(60L));
            return 2;
        });

        MaintenanceJobRunner runner = new MaintenanceJobRunner(
                assetsService, thumbnailService, subscriptionService, creditBalanceService,
                properties, clockNanos::get);

        MaintenanceJobRunner.MaintenanceRunReport report = runner.executeMaintenancePass();

        assertThat(report.exitCode()).isZero();
        assertThat(report.thumbnailJobsProcessed()).isEqualTo(2);
        assertThat(report.completedSteps()).containsExactly("thumbnail-jobs");
        assertThat(report.skippedSteps()).containsExactly(
                "storage-cleanup-and-reconcile",
                "ocr-timeout",
                "subscription-plan-transitions",
                "subscription-auto-renewals",
                "daily-credit-safety-sweep");
        assertThat(report.failedSteps()).isEmpty();
        verify(assetsService, never()).cleanupFailedUploadAssets(anyInt(), anyLong());
        verify(subscriptionService, never()).processDuePlanTransitions(anyLong(), anyInt());
    }

    @Test
    void runnerIsolatesStepFailureContinuesOtherStepsAndReturnsNonZeroExitCode() {
        AssetsService assetsService = mock(AssetsService.class);
        ThumbnailService thumbnailService = mock(ThumbnailService.class);
        SubscriptionService subscriptionService = mock(SubscriptionService.class);
        CreditBalanceService creditBalanceService = mock(CreditBalanceService.class);

        MaintenanceJobProperties properties = new MaintenanceJobProperties();
        doThrow(new RuntimeException("GCS unavailable"))
                .when(assetsService).cleanupFailedUploadAssets(anyInt(), anyLong());
        when(subscriptionService.processDuePlanTransitions(anyLong(), anyInt())).thenReturn(3);
        when(subscriptionService.processAutoRenewals(anyLong(), anyInt())).thenReturn(1);
        when(creditBalanceService.resetExpiredDailyCredits(anyLong())).thenReturn(4);

        MaintenanceJobRunner runner = new MaintenanceJobRunner(
                assetsService, thumbnailService, subscriptionService, creditBalanceService, properties);

        MaintenanceJobRunner.MaintenanceRunReport report = runner.executeMaintenancePass();

        assertThat(report.exitCode()).isEqualTo(1);
        assertThat(runner.getExitCode()).isEqualTo(1);
        assertThat(report.failedSteps()).containsExactly("storage-cleanup-and-reconcile");
        assertThat(report.completedSteps()).containsExactly(
                "thumbnail-jobs",
                "ocr-timeout",
                "subscription-plan-transitions",
                "subscription-auto-renewals",
                "daily-credit-safety-sweep");
        assertThat(report.planTransitionsProcessed()).isEqualTo(3);
        assertThat(report.autoRenewalsProcessed()).isEqualTo(1);
        assertThat(report.dailyCreditsReset()).isEqualTo(4);
    }
}
