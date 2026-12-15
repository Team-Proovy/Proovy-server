package com.proovy.domain.credit.service;

import com.proovy.domain.credit.entity.*;
import com.proovy.domain.credit.repository.CreditBalanceRepository;
import com.proovy.domain.credit.repository.CreditHistoryRepository;
import com.proovy.domain.user.entity.PlanType;
import com.proovy.domain.user.entity.User;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.response.ErrorCode;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class CreditBalanceService {
    private static final ZoneId BILLING_ZONE = ZoneId.of("Asia/Seoul");
    private static final int DAILY_CREDIT_RESET_BATCH_SIZE = 500;
    private static final int MAX_DAILY_CREDIT_RESET_ITERATIONS = 100;

    private final CreditBalanceRepository creditBalanceRepository;
    private final CreditBalanceCreator creditBalanceCreator;
    private final CreditHistoryRepository creditHistoryRepository;
    private final PlatformTransactionManager transactionManager;
    private final EntityManager entityManager;

    /**
     * 조회용 잔액. 잠그지 않으므로 잔액 row에 쓰지 않는다. 만료된 일일 크레딧은 리셋된 값으로 계산만 하고
     * 실제 리셋은 잠금 경로(스케줄러·차감·지급)가 수행한다.
     */
    @Transactional(readOnly = true)
    public CreditBalanceSnapshot getBalanceSnapshot(Long userId) {
        CreditBalance balance = creditBalanceRepository.findByUserId(userId)
                .orElseGet(() -> {
                    // 가입 보너스는 signup 경로에서만 지급됩니다.
                    createInitialBalanceSafely(userId, 0);
                    return creditBalanceRepository.findByUserId(userId)
                            .orElseThrow(() -> new BusinessException(ErrorCode.CREDIT4041));
                });

        LocalDateTime now = nowInBillingZone();
        boolean dailyExpired = isDailyExpired(balance, now);
        return new CreditBalanceSnapshot(
                dailyExpired ? balance.getDailyFreeLimit() : balance.getDailyFreeCredit(),
                balance.getDailyFreeLimit(),
                dailyExpired ? nextDailyResetAt(now) : balance.getDailyExpiresAt(),
                balance.getFreeCredit(),
                balance.getPaidCredit(),
                balance.getPaidExpiresAt());
    }

    @Transactional
    public CreditBalance getOrCreateBalanceForUpdate(Long userId) {
        return lockAndRefresh(userId);
    }

    /**
     * 호출자 transaction 안에서 잔액 row를 잠그고(없으면 같은 transaction에서 생성) 만료된 일일 크레딧을 갱신한다.
     * 독립 commit이 없다. 요청 사용량 차감·보상({@code RequestUsageService})이 쓴다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public CreditBalance lockBalanceInCurrentTransaction(Long userId) {
        return lockAndRefresh(userId);
    }

    private CreditBalance lockAndRefresh(Long userId) {
        CreditBalance balance = creditBalanceRepository.findByUserIdForUpdate(userId)
                .orElseGet(() -> {
                    creditBalanceCreator.insertInitialBalanceIfAbsent(userId);
                    return creditBalanceRepository.findByUserIdForUpdate(userId)
                            .orElseThrow(() -> new BusinessException(ErrorCode.CREDIT4041));
                });
        // 같은 persistence context에 이미 로드된 인스턴스면 잠금 조회도 캐시된 상태를 돌려준다.
        // 잠근 뒤 다시 읽어 그 사이 commit된 차감·보상을 덮어쓰지 않게 한다.
        entityManager.refresh(balance);

        refreshDailyCreditIfExpired(balance, nowInBillingZone());
        return balance;
    }

    @Transactional
    public CreditBalance createSignupBalance(User user) {
        // FREE 플랜의 dailyCreditLimit 사용 (100)
        int dailyCreditLimit = PlanType.FREE.getDailyCreditLimit();

        CreditBalance balance = CreditBalance.builder()
                .user(user)
                .dailyFreeCredit(dailyCreditLimit)
                .dailyFreeLimit(dailyCreditLimit)
                .dailyExpiresAt(nextDailyResetAt(nowInBillingZone()))
                .freeCredit(0)  // 가입 보너스 없음
                .paidCredit(0)  // FREE 플랜은 월간 크레딧 없음
                .build();

        return creditBalanceRepository.save(balance);
    }

    /**
     * 월간 구독 크레딧 부여 (플랜 변경/갱신 시 호출)
     */
    @Transactional
    public void grantMonthlyCredit(Long userId, PlanType planType, Long userPlanId, int grantAmount) {
        if (planType == PlanType.FREE) {
            return; // FREE 플랜은 월간 크레딧 없음
        }
        if (grantAmount <= 0) {
            log.info("월간 크레딧 지급 스킵(지급량 없음): userId={}, planType={}, userPlanId={}, amount={}",
                    userId, planType, userPlanId, grantAmount);
            return;
        }

        CreditBalance balance = getOrCreateBalanceForUpdate(userId);
        if (balance.isGrantedForPlan(userPlanId)) {
            log.info("월간 크레딧 중복 지급 스킵: userId={}, planType={}, userPlanId={}", userId, planType, userPlanId);
            return;
        }

        LocalDateTime now = nowInBillingZone();
        int dailyCreditLimit = planType.getDailyCreditLimit();

        // 1. Monthly Credit 부여
        balance.addPaidCredit(grantAmount);

        // 2. Daily Limit 업데이트
        if (balance.getDailyFreeLimit() != dailyCreditLimit) {
            log.info("플랜 변경으로 일일 크레딧 한도 변경: userId={}, {} -> {}",
                    userId, balance.getDailyFreeLimit(), dailyCreditLimit);
            balance.updateDailyLimit(dailyCreditLimit);
            balance.resetDailyCredit(nextDailyResetAt(now));
        }

        // 3. Paid Credit 만료일 설정 (1개월 후)
        LocalDateTime expiresAt = now.plusMonths(1);
        balance.setPaidExpiresAt(expiresAt);
        balance.markMonthlyGrantPlan(userPlanId);

        creditBalanceRepository.save(balance);

        // 4. 히스토리 기록
        CreditHistory history = CreditHistory.builder()
                .user(balance.getUser())
                .eventType(CreditEventType.MONTHLY_GRANT)
                .eventName(planType.getDisplayName() + " 플랜 구독 크레딧")
                .description(planType.getDisplayName() + " 플랜 월간 크레딧 " + grantAmount + " 지급")
                .amount(grantAmount)
                .changeType(CreditChangeType.EARN)
                .creditType(CreditType.PAID)
                .balanceAfterDaily(balance.getDailyFreeCredit())
                .balanceAfterFree(balance.getFreeCredit())
                .balanceAfterPaid(balance.getPaidCredit())
                .build();
        creditHistoryRepository.save(history);

        log.info("월간 크레딧 부여 완료: userId={}, planType={}, amount={}", userId, planType, grantAmount);
    }

    private void createInitialBalanceSafely(Long userId, int freeCredit) {
        try {
            creditBalanceCreator.createInitialBalance(userId, freeCredit);
        } catch (DataIntegrityViolationException e) {
            log.warn("크레딧 잔액 동시 생성 감지, userId={}", userId);
        }
    }

    /**
     * 만료된 일일 크레딧 잔여 안전 스윕 (Asia/Seoul 기준).
     *
     * <p>1차 경로는 조회({@link #getBalanceSnapshot}) 및 잠금 차감/지급({@link #lockAndRefresh}) 시 지연 초기화이며,
     * 이 메서드는 유지보수 Job 또는 선택적 스케줄러에서 미접속 계정의 잔여 만료 행을 bounded 시간 예산 내 정리한다.
     */
    @Transactional(readOnly = true)
    public void resetExpiredDailyCredits() {
        resetExpiredDailyCredits(Long.MAX_VALUE);
    }

    @Transactional(readOnly = true)
    public int resetExpiredDailyCredits(long timeBudgetMs) {
        long deadlineNanos = timeBudgetMs == Long.MAX_VALUE
                ? Long.MAX_VALUE
                : System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeBudgetMs));
        LocalDateTime now = nowInBillingZone();
        log.info("[DailyCredit] 일일 크레딧 잔여 만료 안전 스윕 시작: {}", now);

        List<Long> expiredCreditIds = creditBalanceRepository.findExpiredDailyCreditIds(
                now, DAILY_CREDIT_RESET_BATCH_SIZE);

        int totalProcessed = 0;
        int iteration = 0;

        while (!expiredCreditIds.isEmpty()
                && iteration < MAX_DAILY_CREDIT_RESET_ITERATIONS
                && System.nanoTime() < deadlineNanos) {
            iteration++;
            int processedCount = 0;

            for (Long creditBalanceId : expiredCreditIds) {
                if (System.nanoTime() >= deadlineNanos) {
                    break;
                }
                if (resetDailyCreditInNewTransaction(creditBalanceId, now)) {
                    processedCount++;
                }
            }

            totalProcessed += processedCount;
            log.info("[DailyCredit] 일일 크레딧 초기화 배치 완료: batchSize={}, processed={}, total={}",
                    expiredCreditIds.size(), processedCount, totalProcessed);

            if (processedCount == 0 || System.nanoTime() >= deadlineNanos) {
                break;
            }

            // 다음 배치 조회
            expiredCreditIds = creditBalanceRepository.findExpiredDailyCreditIds(
                    now, DAILY_CREDIT_RESET_BATCH_SIZE);
        }

        if (!expiredCreditIds.isEmpty() && iteration >= MAX_DAILY_CREDIT_RESET_ITERATIONS) {
            log.warn("[DailyCredit] 최대 반복 횟수 초과로 배치 중단: iteration={}, remainingBatchSize={}, totalProcessed={}",
                    iteration, expiredCreditIds.size(), totalProcessed);
        }

        log.info("[DailyCredit] 일일 크레딧 잔여 만료 안전 스윕 완료: totalProcessed={}", totalProcessed);
        return totalProcessed;
    }

    private boolean resetDailyCreditInNewTransaction(Long creditBalanceId, LocalDateTime now) {
        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        try {
            return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
                // 잠그고 읽어야 리셋 UPDATE가 동시에 commit된 차감·보상을 덮어쓰지 않는다
                CreditBalance balance = creditBalanceRepository.findByIdForUpdate(creditBalanceId)
                        .orElse(null);

                if (balance == null) {
                    return false;
                }

                // 이중 체크: 정말 만료되었는지 확인
                if (balance.getDailyExpiresAt() == null || balance.getDailyExpiresAt().isAfter(now)) {
                    return false;
                }

                // 일일 크레딧 초기화
                LocalDateTime nextResetAt = nextDailyResetAt(now);
                balance.resetDailyCredit(nextResetAt);
                creditBalanceRepository.save(balance);

                log.debug("[DailyCredit] 일일 크레딧 초기화: userId={}, limit={}, nextResetAt={}",
                        balance.getUser().getId(), balance.getDailyFreeLimit(), nextResetAt);

                return true;
            }));
        } catch (Exception e) {
            log.warn("[DailyCredit] 일일 크레딧 초기화 실패: creditBalanceId={}, error={}",
                    creditBalanceId, e.getMessage());
            return false;
        }
    }

    private LocalDateTime nowInBillingZone() {
        return ZonedDateTime.now(BILLING_ZONE).toLocalDateTime();
    }

    private LocalDateTime nextDailyResetAt(LocalDateTime now) {
        return now.toLocalDate().plusDays(1).atStartOfDay();
    }

    private static boolean isDailyExpired(CreditBalance balance, LocalDateTime now) {
        LocalDateTime expiresAt = balance.getDailyExpiresAt();
        return expiresAt != null && !expiresAt.isAfter(now);
    }

    // 잠금 경로에서만 호출한다 (row를 잠그지 않고 쓰면 lost update가 생긴다)
    private void refreshDailyCreditIfExpired(CreditBalance balance, LocalDateTime now) {
        if (!isDailyExpired(balance, now)) {
            return;
        }
        LocalDateTime expiresAt = balance.getDailyExpiresAt();

        LocalDateTime nextResetAt = nextDailyResetAt(now);
        balance.resetDailyCredit(nextResetAt);
        creditBalanceRepository.save(balance);

        log.info("[DailyCredit] 접근 시 만료 감지로 즉시 초기화: userId={}, prevExpiresAt={}, nextResetAt={}",
                balance.getUser().getId(), expiresAt, nextResetAt);
    }
}
