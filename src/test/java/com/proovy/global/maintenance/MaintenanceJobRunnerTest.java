package com.proovy.global.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.proovy.domain.asset.index.AssetIndexCoordinationService;
import com.proovy.domain.asset.index.AssetIndexWorker;
import com.proovy.domain.asset.service.AssetsService;
import com.proovy.domain.credit.service.CreditBalanceService;
import com.proovy.domain.run.dispatch.RunRuntimeCleanupService;
import com.proovy.domain.user.service.SubscriptionService;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class MaintenanceJobRunnerTest {

    private final RunRuntimeCleanupService runtimeCleanup = mock(RunRuntimeCleanupService.class);
    private final Instant wallTime = Instant.parse("2026-11-29T00:00:00Z");
    private final Clock wallClock = Clock.fixed(wallTime, ZoneOffset.UTC);

    @Test
    void runnerHonorsOverallTimeBudgetAndSkipsRemainingStepsWhenExhausted() {
        AssetsService assetsService = mock(AssetsService.class);
        ThumbnailService thumbnailService = mock(ThumbnailService.class);
        SubscriptionService subscriptionService = mock(SubscriptionService.class);
        CreditBalanceService creditBalanceService = mock(CreditBalanceService.class);
        RunDispatchReservationRetentionService retentionService = mock(RunDispatchReservationRetentionService.class);

        MaintenanceJobProperties properties = new MaintenanceJobProperties();
        properties.setTotalTimeBudgetMs(50L);
        properties.setThumbnailTimeBudgetMs(50L);
        properties.setReconcileTimeBudgetMs(50L);

        AtomicLong clockNanos = new AtomicLong(1_000_000L);
        when(thumbnailService.processDueThumbnailJobsBounded(anyInt(), anyLong(), any())).thenAnswer(inv -> {
            // 첫 단계에서 전체 예산(50ms)을 모두 소비한 상황 시뮬레이션
            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(60L));
            return new ThumbnailService.ThumbnailBatchResult(2, 0, true);
        });

        MaintenanceJobRunner runner = new MaintenanceJobRunner(
                assetsService, thumbnailService, subscriptionService, creditBalanceService,
                retentionService, runtimeCleanup, properties, wallClock, clockNanos::get);

        MaintenanceJobRunner.MaintenanceRunReport report = runner.executeMaintenancePass();

        assertThat(report.exitCode()).isZero();
        assertThat(report.thumbnailJobsProcessed()).isEqualTo(2);
        assertThat(report.completedSteps()).containsExactly("thumbnail-jobs");
        assertThat(report.deferredSteps()).containsExactly("thumbnail-jobs");
        assertThat(report.skippedSteps()).containsExactly(
                "run-runtime-cleanup",
                "storage-cleanup-and-reconcile",
                "ocr-timeout",
                "subscription-plan-transitions",
                "subscription-auto-renewals",
                "daily-credit-safety-sweep",
                "dispatch-reservation-retention");
        assertThat(report.failedSteps()).isEmpty();
        verify(runtimeCleanup, never()).drainDueCleanups(anyInt(), any());
        verify(assetsService, never()).cleanupFailedUploadAssetsBounded(anyInt(), anyInt(), anyLong(), any());
        verify(subscriptionService, never()).processDuePlanTransitions(anyLong(), anyInt());
        verify(retentionService, never()).pruneExpiredReservations(any(), any(), anyInt(), anyInt(), anyLong(), any());
    }

    @Test
    void runnerIsolatesStepFailureContinuesOtherStepsAndReturnsNonZeroExitCode() {
        AssetsService assetsService = mock(AssetsService.class);
        ThumbnailService thumbnailService = mock(ThumbnailService.class);
        SubscriptionService subscriptionService = mock(SubscriptionService.class);
        CreditBalanceService creditBalanceService = mock(CreditBalanceService.class);
        RunDispatchReservationRetentionService retentionService = mock(RunDispatchReservationRetentionService.class);

        MaintenanceJobProperties properties = new MaintenanceJobProperties();
        when(thumbnailService.processDueThumbnailJobsBounded(anyInt(), anyLong(), any()))
                .thenReturn(new ThumbnailService.ThumbnailBatchResult(0, 0, false));
        doThrow(new RuntimeException("GCS unavailable"))
                .when(assetsService).cleanupFailedUploadAssetsBounded(anyInt(), anyInt(), anyLong(), any());
        when(assetsService.markTimedOutOcrAsFailed(anyInt(), anyLong(), any()))
                .thenReturn(new AssetsService.BoundedMaintenanceResult(0, false));
        when(subscriptionService.processDuePlanTransitions(anyLong(), anyInt())).thenReturn(3);
        when(subscriptionService.processAutoRenewals(anyLong(), anyInt())).thenReturn(1);
        when(creditBalanceService.resetExpiredDailyCredits(anyLong())).thenReturn(4);
        when(retentionService.pruneExpiredReservations(
                any(Duration.class), any(Duration.class), anyInt(), anyInt(), anyLong(), any()))
                .thenReturn(new RunDispatchReservationRetentionService.RetentionPruneResult(5, true, false));

        MaintenanceJobRunner runner = new MaintenanceJobRunner(
                assetsService, thumbnailService, subscriptionService, creditBalanceService,
                retentionService, runtimeCleanup, properties, wallClock, System::nanoTime);

        MaintenanceJobRunner.MaintenanceRunReport report = runner.executeMaintenancePass();

        assertThat(report.exitCode()).isEqualTo(1);
        assertThat(runner.getExitCode()).isEqualTo(1);
        assertThat(report.failedSteps()).containsExactly("storage-cleanup-and-reconcile");
        assertThat(report.completedSteps()).containsExactly(
                "thumbnail-jobs",
                "run-runtime-cleanup",
                "ocr-timeout",
                "subscription-plan-transitions",
                "subscription-auto-renewals",
                "daily-credit-safety-sweep",
                "dispatch-reservation-retention");
        assertThat(report.planTransitionsProcessed()).isEqualTo(3);
        assertThat(report.autoRenewalsProcessed()).isEqualTo(1);
        assertThat(report.dailyCreditsReset()).isEqualTo(4);
        assertThat(report.reservationsPruned()).isEqualTo(5);
    }

    @Test
    void runnerMarksAbsentV12TableAsSkippedAndRecordsStageOverrunAsDeferred() {
        AssetsService assetsService = mock(AssetsService.class);
        ThumbnailService thumbnailService = mock(ThumbnailService.class);
        SubscriptionService subscriptionService = mock(SubscriptionService.class);
        CreditBalanceService creditBalanceService = mock(CreditBalanceService.class);
        RunDispatchReservationRetentionService retentionService = mock(RunDispatchReservationRetentionService.class);

        MaintenanceJobProperties properties = new MaintenanceJobProperties();
        properties.setTotalTimeBudgetMs(500L);
        properties.setThumbnailTimeBudgetMs(20L);
        properties.setReconcileTimeBudgetMs(100L);
        properties.setOcrTimeBudgetMs(100L);
        properties.setSubscriptionTimeBudgetMs(100L);
        properties.setDailyCreditSweepTimeBudgetMs(100L);
        properties.setReservationRetentionTimeBudgetMs(100L);

        AtomicLong clockNanos = new AtomicLong(1_000_000L);
        // 마지막 원소 실행이 썸네일 단계 예산(20ms)을 넘겼지만 서비스가 deferred=false를 반환한 경우에도
        // runner가 초과 시간을 관측해 deferredSteps에 기록한다
        when(thumbnailService.processDueThumbnailJobsBounded(anyInt(), anyLong(), any())).thenAnswer(inv -> {
            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(35L));
            return new ThumbnailService.ThumbnailBatchResult(1, 0, false);
        });
        when(assetsService.cleanupFailedUploadAssetsBounded(anyInt(), anyInt(), anyLong(), any()))
                .thenReturn(new AssetsService.BoundedMaintenanceResult(0, false));
        when(assetsService.markTimedOutOcrAsFailed(anyInt(), anyLong(), any()))
                .thenReturn(new AssetsService.BoundedMaintenanceResult(0, false));
        when(subscriptionService.processDuePlanTransitions(anyLong(), anyInt())).thenReturn(0);
        when(subscriptionService.processAutoRenewals(anyLong(), anyInt())).thenReturn(0);
        when(creditBalanceService.resetExpiredDailyCredits(anyLong())).thenReturn(0);
        when(retentionService.pruneExpiredReservations(
                any(Duration.class), any(Duration.class), anyInt(), anyInt(), anyLong(), any()))
                .thenReturn(new RunDispatchReservationRetentionService.RetentionPruneResult(0, false, false));

        MaintenanceJobRunner runner = new MaintenanceJobRunner(
                assetsService, thumbnailService, subscriptionService, creditBalanceService,
                retentionService, runtimeCleanup, properties, wallClock, clockNanos::get);

        MaintenanceJobRunner.MaintenanceRunReport report = runner.executeMaintenancePass();

        assertThat(report.exitCode()).isZero();
        assertThat(report.deferredSteps()).containsExactly("thumbnail-jobs");
        assertThat(report.skippedSteps()).containsExactly("dispatch-reservation-retention");
        assertThat(report.completedSteps()).doesNotContain("dispatch-reservation-retention");
    }
    @Test
    void runtimeCleanupUsesTheSmallerStageOrRemainingBudgetAndReportsCompletion() {
        var assets = mock(AssetsService.class);
        var thumbnail = mock(ThumbnailService.class);
        var subscriptions = mock(SubscriptionService.class);
        var credits = mock(CreditBalanceService.class);
        var retention = mock(RunDispatchReservationRetentionService.class);
        var runtimeProperties = new MaintenanceJobProperties();
        runtimeProperties.setTotalTimeBudgetMs(100L);
        runtimeProperties.setRuntimeCleanupTimeBudgetMs(80L);
        runtimeProperties.setRuntimeCleanupBatchSize(17);
        var monotonic = new AtomicLong();
        when(thumbnail.processDueThumbnailJobsBounded(anyInt(), anyLong(), any())).thenAnswer(ignored -> {
            monotonic.set(TimeUnit.MILLISECONDS.toNanos(65));
            return new ThumbnailService.ThumbnailBatchResult(0, 0, false);
        });
        when(runtimeCleanup.drainDueCleanups(17, wallTime.plusMillis(35))).thenAnswer(ignored -> {
            monotonic.set(TimeUnit.MILLISECONDS.toNanos(100));
            return 2;
        });
        var runner = new MaintenanceJobRunner(assets, thumbnail, subscriptions, credits, retention,
                runtimeCleanup, runtimeProperties, wallClock, monotonic::get);

        var report = runner.executeMaintenancePass();

        verify(runtimeCleanup).drainDueCleanups(17, wallTime.plusMillis(35));
        assertThat(report.runtimeCleanupsCompleted()).isEqualTo(2);
        assertThat(report.completedSteps()).contains("run-runtime-cleanup");
        assertThat(report.deferredSteps()).contains("run-runtime-cleanup");
        assertThat(report.skippedSteps()).contains("storage-cleanup-and-reconcile");
        assertThat(report.exitCode()).isZero();
    }

    @Test
    void runtimeCleanupFailureUsesStageCapAndMarksTheJobFailed() {
        var properties = new MaintenanceJobProperties();
        properties.setRuntimeCleanupTimeBudgetMs(20L);
        var runner = new MaintenanceJobRunner(mock(AssetsService.class), mock(ThumbnailService.class),
                mock(SubscriptionService.class), mock(CreditBalanceService.class), null, runtimeCleanup,
                properties, wallClock, () -> 0L);
        doThrow(new IllegalStateException("cleanup unavailable"))
                .when(runtimeCleanup).drainDueCleanups(100, wallTime.plusMillis(20));

        var report = runner.executeMaintenancePass();

        assertThat(report.exitCode()).isEqualTo(1);
        assertThat(report.failedSteps()).containsExactly("run-runtime-cleanup");
        assertThat(report.completedSteps()).contains("storage-cleanup-and-reconcile");
    }

    @Test
    void runnerExecutesBoundedAssetIndexRevokesAndJobsWithBudgetCapsAndSummaries() {
        var assets = mock(AssetsService.class);
        var thumbnail = mock(ThumbnailService.class);
        var subscriptions = mock(SubscriptionService.class);
        var credits = mock(CreditBalanceService.class);
        var retention = mock(RunDispatchReservationRetentionService.class);
        var indexCoord = mock(AssetIndexCoordinationService.class);
        var indexWorker = mock(AssetIndexWorker.class);

        var properties = new MaintenanceJobProperties();
        properties.setTotalTimeBudgetMs(100L);
        properties.setAssetIndexRevokeBatchSize(7);
        properties.setAssetIndexRevokeTimeBudgetMs(25L);
        properties.setAssetIndexMaxBatches(3);
        properties.setAssetIndexTimeBudgetMs(40L);
        properties.setAssetIndexMinBatchStartBudgetMs(30L);
        properties.setAssetIndexCommitReserveMs(5L);

        when(thumbnail.processDueThumbnailJobsBounded(anyInt(), anyLong(), any()))
                .thenReturn(new ThumbnailService.ThumbnailBatchResult(0, 0, false));
        when(indexCoord.drainDueRevokesBounded(anyInt(), anyLong(), any()))
                .thenReturn(new AssetIndexCoordinationService.BoundedRevokeDrainResult(2, true));
        when(indexWorker.drainDueIndexBatchesBounded(anyInt(), anyLong(), anyLong(), anyLong(), anyLong(), any()))
                .thenReturn(new AssetIndexWorker.BoundedIndexDrainResult(3, 2, true));
        when(assets.cleanupFailedUploadAssetsBounded(anyInt(), anyInt(), anyLong(), any()))
                .thenReturn(new AssetsService.BoundedMaintenanceResult(0, false));
        when(assets.markTimedOutOcrAsFailed(anyInt(), anyLong(), any()))
                .thenReturn(new AssetsService.BoundedMaintenanceResult(0, false));
        when(retention.pruneExpiredReservations(
                any(Duration.class), any(Duration.class), anyInt(), anyInt(), anyLong(), any()))
                .thenReturn(new RunDispatchReservationRetentionService.RetentionPruneResult(0, true, false));

        var runner = new MaintenanceJobRunner(
                assets, thumbnail, subscriptions, credits, retention, runtimeCleanup,
                indexCoord, indexWorker, properties, wallClock, () -> 1_000L);

        var report = runner.executeMaintenancePass();

        verify(indexCoord).drainDueRevokesBounded(eq(7), eq(25L), any());
        verify(indexWorker).drainDueIndexBatchesBounded(eq(3), eq(40L), eq(30L), eq(5L), eq(60_000L), any());
        assertThat(report.exitCode()).isZero();
        assertThat(report.assetIndexRevokesCompleted()).isEqualTo(2);
        assertThat(report.assetIndexBatchesProcessed()).isEqualTo(3);
        assertThat(report.completedSteps()).contains("asset-index-revokes", "asset-index-jobs");
        assertThat(report.deferredSteps()).contains("asset-index-revokes", "asset-index-jobs");
        assertThat(report.failedSteps()).isEmpty();
    }

    @Test
    void runnerSkipsAssetIndexStagesWhenOverallBudgetExhaustedBeforeThem() {
        var assets = mock(AssetsService.class);
        var thumbnail = mock(ThumbnailService.class);
        var subscriptions = mock(SubscriptionService.class);
        var credits = mock(CreditBalanceService.class);
        var retention = mock(RunDispatchReservationRetentionService.class);
        var indexCoord = mock(AssetIndexCoordinationService.class);
        var indexWorker = mock(AssetIndexWorker.class);

        var properties = new MaintenanceJobProperties();
        properties.setTotalTimeBudgetMs(50L);
        var monotonic = new AtomicLong(1_000_000L);
        when(thumbnail.processDueThumbnailJobsBounded(anyInt(), anyLong(), any())).thenAnswer(ignored -> {
            monotonic.addAndGet(TimeUnit.MILLISECONDS.toNanos(60L));
            return new ThumbnailService.ThumbnailBatchResult(1, 0, true);
        });

        var runner = new MaintenanceJobRunner(
                assets, thumbnail, subscriptions, credits, retention, runtimeCleanup,
                indexCoord, indexWorker, properties, wallClock, monotonic::get);

        var report = runner.executeMaintenancePass();

        assertThat(report.exitCode()).isZero();
        assertThat(report.skippedSteps()).contains("asset-index-revokes", "asset-index-jobs");
        verify(indexCoord, never()).drainDueRevokesBounded(anyInt(), anyLong(), any());
        verify(indexWorker, never()).drainDueIndexBatchesBounded(anyInt(), anyLong(), anyLong(), anyLong(), anyLong(), any());
    }

    @Test
    void runnerRejectsInconsistentAssetIndexBudgetConfiguration() {
        var properties = new MaintenanceJobProperties();
        properties.setAssetIndexTimeBudgetMs(100_000L);
        properties.setAssetIndexMinBatchStartBudgetMs(125_000L);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new MaintenanceJobRunner(
                mock(AssetsService.class), mock(ThumbnailService.class),
                mock(SubscriptionService.class), mock(CreditBalanceService.class),
                mock(RunDispatchReservationRetentionService.class), runtimeCleanup,
                properties, wallClock, () -> 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("asset-index-time-budget-ms");
    }

}
