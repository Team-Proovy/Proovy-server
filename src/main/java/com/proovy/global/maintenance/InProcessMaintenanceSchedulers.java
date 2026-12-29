package com.proovy.global.maintenance;

import com.proovy.domain.asset.service.AssetsService;
import com.proovy.domain.credit.service.CreditBalanceService;
import com.proovy.domain.user.service.SubscriptionService;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 인프로세스 {@code @Scheduled} 유지보수 진입점.
 *
 * <p>{@code PROOVY_IN_PROCESS_SCHEDULERS_ENABLED=false}({@code proovy.in-process-schedulers-enabled=false})
 * 또는 {@code maintenance-job} 프로파일에서는 등록되지 않아 scale-to-zero 공개 Server 인스턴스의
 * 불필요한 내부 타이머·유휴 꼬리 과금을 방지한다.
 */
@Component
@Profile("!maintenance-job")
@ConditionalOnProperty(
        name = "proovy.in-process-schedulers-enabled",
        havingValue = "true",
        matchIfMissing = true)
@RequiredArgsConstructor
public class InProcessMaintenanceSchedulers {

    private final AssetsService assetsService;
    private final ThumbnailService thumbnailService;
    private final SubscriptionService subscriptionService;
    private final CreditBalanceService creditBalanceService;

    @Scheduled(fixedRate = 300000, initialDelayString = "${proovy.asset.cleanup-initial-delay-ms:0}")
    public void cleanupFailedUploadAssets() {
        assetsService.cleanupFailedUploadAssets();
    }

    @Scheduled(fixedRate = 300000)
    public void markTimedOutOcrAsFailed() {
        assetsService.markTimedOutOcrAsFailed();
    }

    @Scheduled(
            initialDelayString = "${proovy.thumbnail.job-initial-delay-ms:60000}",
            fixedDelayString = "${proovy.thumbnail.job-fixed-delay-ms:300000}")
    public void processDueThumbnailJobs() {
        thumbnailService.processDueThumbnailJobs();
    }

    @Scheduled(fixedDelayString = "${proovy.subscription.plan-transition-fixed-delay-ms:60000}")
    public void processDuePlanTransitions() {
        subscriptionService.processDuePlanTransitions();
    }

    @Scheduled(fixedDelayString = "${proovy.subscription.auto-renew-fixed-delay-ms:60000}")
    public void processAutoRenewals() {
        subscriptionService.processAutoRenewals();
    }

    @Scheduled(cron = "0 0 0 * * *", zone = "Asia/Seoul")
    public void resetExpiredDailyCredits() {
        creditBalanceService.resetExpiredDailyCredits();
    }
}
