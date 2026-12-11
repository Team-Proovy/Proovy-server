package com.proovy.domain.user.service;

import com.proovy.domain.credit.service.CreditBalanceService;
import com.proovy.domain.user.dto.request.UpgradePlanRequest;
import com.proovy.domain.user.dto.response.SubscriptionResponse;
import com.proovy.domain.user.entity.PlanType;
import com.proovy.domain.user.entity.User;
import com.proovy.domain.user.entity.UserPlan;
import com.proovy.domain.user.repository.UserPlanRepository;
import com.proovy.domain.user.repository.UserRepository;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.response.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SubscriptionService {
    private static final ZoneId BILLING_ZONE = ZoneId.of("Asia/Seoul");
    private static final int PLAN_TRANSITION_BATCH_SIZE = 200;

    private final UserRepository userRepository;
    private final UserPlanRepository userPlanRepository;
    private final PlatformTransactionManager transactionManager;
    private final CreditBalanceService creditBalanceService;

    @Transactional
    public SubscriptionResponse getSubscription(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER4041));

        reconcileDueSubscriptionForUser(userId);

        UserPlan userPlan = userPlanRepository.findActiveByUserId(userId)
                .orElseGet(() -> createDefaultFreePlan(user));

        return SubscriptionResponse.from(userPlan);
    }

    @Transactional
    public SubscriptionResponse upgradePlan(Long userId, UpgradePlanRequest request) {
        User user = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER4041));

        reconcileDueSubscriptionForUser(userId);

        PlanType requestedPlanType = validateAndGetPlanType(request.planType());

        UserPlan currentPlan = userPlanRepository.findActiveByUserIdForUpdate(userId)
                .orElseGet(() -> createDefaultFreePlan(user));

        if (requestedPlanType == currentPlan.getPlanType()) {
            if (requestedPlanType == PlanType.FREE) {
                throw new BusinessException(ErrorCode.USER4004);
            }
            if (currentPlan.getCanceledAt() != null) {
                currentPlan.resumeAutoRenew();
                return SubscriptionResponse.from(currentPlan);
            }
            throw new BusinessException(ErrorCode.USER4002);
        }

        if (requestedPlanType.getLevel() > currentPlan.getPlanType().getLevel()) {
            return changePlanImmediately(user, currentPlan, requestedPlanType);
        }

        return schedulePlanChange(currentPlan, requestedPlanType);
    }

    @Transactional
    public SubscriptionResponse cancelSubscription(Long userId) {
        userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER4041));

        reconcileDueSubscriptionForUser(userId);

        UserPlan activePlan = userPlanRepository.findActiveByUserIdForUpdate(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER4042));

        return schedulePlanChange(activePlan, PlanType.FREE);
    }

    @Transactional
    public SubscriptionResponse resumeSubscription(Long userId) {
        userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER4041));

        reconcileDueSubscriptionForUser(userId);

        UserPlan activePlan = userPlanRepository.findActiveByUserIdForUpdate(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER4042));

        if (activePlan.getPlanType() == PlanType.FREE) {
            throw new BusinessException(ErrorCode.USER4004);
        }

        if (activePlan.getCanceledAt() == null) {
            throw new BusinessException(ErrorCode.USER4007);
        }

        activePlan.resumeAutoRenew();
        return SubscriptionResponse.from(activePlan);
    }

    /**
     * 예약된 플랜 변경 배치 처리 (플랜 취소·다운그레이드 만료 전환).
     *
     * <p>min-instances=0 환경에서 저빈도 유지보수 Job(예: 6시간~1일 1회)이 미접속 계정의 만료 전환을 수렴시키며,
     * 활성 사용자는 수동 조회/변경({@link #getSubscription}, {@link #upgradePlan}, {@link #cancelSubscription},
     * {@link #resumeSubscription}) 시 동일 행 잠금({@code PESSIMISTIC_WRITE})으로 즉시 수렴해 배치 지연과 무관하게 일관성을 보장한다.
     */
    @Transactional(readOnly = true)
    public void processDuePlanTransitions() {
        processDuePlanTransitions(Long.MAX_VALUE, 1);
    }

    @Transactional(readOnly = true)
    public int processDuePlanTransitions(long timeBudgetMs, int maxBatches) {
        long deadlineNanos = timeBudgetMs == Long.MAX_VALUE
                ? Long.MAX_VALUE
                : System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeBudgetMs));
        int boundedBatches = Math.max(1, maxBatches);
        int totalProcessed = 0;

        for (int batch = 0; batch < boundedBatches && System.nanoTime() < deadlineNanos; batch++) {
            LocalDateTime now = nowInBillingZone();
            List<Long> duePlanIds = userPlanRepository.findDueScheduledChangeIds(now, PLAN_TRANSITION_BATCH_SIZE);
            if (duePlanIds.isEmpty()) {
                break;
            }
            int processedCount = 0;
            for (Long duePlanId : duePlanIds) {
                if (System.nanoTime() >= deadlineNanos) {
                    break;
                }
                if (processDuePlanTransitionInNewTransaction(duePlanId, now)) {
                    processedCount++;
                }
            }
            totalProcessed += processedCount;
            log.info("예약된 플랜 변경 처리 완료: batch={}, requestedCount={}, processedCount={}",
                    batch + 1, duePlanIds.size(), processedCount);
            if (processedCount == 0 || duePlanIds.size() < PLAN_TRANSITION_BATCH_SIZE) {
                break;
            }
        }
        return totalProcessed;
    }

    /**
     * 자동 갱신 배치 처리 (같은 플랜으로 1개월 연장 + 월간 크레딧 멱등 지급).
     *
     * <p>저빈도 유지보수 Job 실행 사이의 지연 시간 동안 사용자가 구독 조회·변경을 요청하면
     * {@link #reconcileDueSubscriptionForUser(Long)}가 동일 행 잠금과 {@code lastMonthlyGrantPlanId} 중복 방지로
     * 배치와 동일한 갱신 결과를 즉시 반영한다.
     */
    @Transactional(readOnly = true)
    public void processAutoRenewals() {
        processAutoRenewals(Long.MAX_VALUE, 1);
    }

    @Transactional(readOnly = true)
    public int processAutoRenewals(long timeBudgetMs, int maxBatches) {
        long deadlineNanos = timeBudgetMs == Long.MAX_VALUE
                ? Long.MAX_VALUE
                : System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeBudgetMs));
        int boundedBatches = Math.max(1, maxBatches);
        int totalProcessed = 0;

        for (int batch = 0; batch < boundedBatches && System.nanoTime() < deadlineNanos; batch++) {
            LocalDateTime now = nowInBillingZone();
            List<Long> autoRenewPlanIds = userPlanRepository.findDueAutoRenewIds(now, PLAN_TRANSITION_BATCH_SIZE);
            if (autoRenewPlanIds.isEmpty()) {
                break;
            }
            int processedCount = 0;
            for (Long planId : autoRenewPlanIds) {
                if (System.nanoTime() >= deadlineNanos) {
                    break;
                }
                if (processAutoRenewInNewTransaction(planId, now)) {
                    processedCount++;
                }
            }
            totalProcessed += processedCount;
            log.info("자동 갱신 처리 완료: batch={}, requestedCount={}, processedCount={}",
                    batch + 1, autoRenewPlanIds.size(), processedCount);
            if (processedCount == 0 || autoRenewPlanIds.size() < PLAN_TRANSITION_BATCH_SIZE) {
                break;
            }
        }
        return totalProcessed;
    }

    private PlanType validateAndGetPlanType(String planTypeStr) {
        if (planTypeStr == null || planTypeStr.trim().isEmpty()) {
            throw new BusinessException(ErrorCode.USER4001);
        }
        try {
            return PlanType.valueOf(planTypeStr.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.USER4001);
        }
    }

    private SubscriptionResponse changePlanImmediately(User user, UserPlan currentPlan, PlanType targetPlan) {
        try {
            if (currentPlan.getId() != null) {
                currentPlan.deactivate();
                userPlanRepository.flush();
            }

            LocalDateTime startedAt = nowInBillingZone();
            UserPlan newPlan = buildNextActivePlan(user, targetPlan, startedAt);
            UserPlan savedPlan = userPlanRepository.save(newPlan);
            userPlanRepository.flush();

            // 유료 플랜으로 변경 시 월간 크레딧 부여
            if (targetPlan != PlanType.FREE) {
                int grantAmount = calculateImmediateGrantAmount(currentPlan.getPlanType(), targetPlan);
                creditBalanceService.grantMonthlyCredit(user.getId(), targetPlan, savedPlan.getId(), grantAmount);
            }

            return SubscriptionResponse.from(savedPlan);
        } catch (DataIntegrityViolationException e) {
            log.warn("동시 플랜 변경 충돌 감지: userId={}, requestedPlan={}", user.getId(), targetPlan, e);
            throw new BusinessException(ErrorCode.USER4092);
        }
    }

    private SubscriptionResponse schedulePlanChange(UserPlan activePlan, PlanType targetPlan) {
        if (activePlan.getPlanType() == PlanType.FREE) {
            throw new BusinessException(ErrorCode.USER4004);
        }

        PlanType currentScheduledNextPlan = resolveNextPlanType(activePlan);
        if (activePlan.getCanceledAt() != null && currentScheduledNextPlan == targetPlan) {
            throw new BusinessException(ErrorCode.USER4005);
        }

        if (activePlan.getExpiredAt() == null) {
            return changePlanImmediately(activePlan.getUser(), activePlan, targetPlan);
        }

        LocalDateTime canceledAt = nowInBillingZone();
        activePlan.schedulePlanChange(targetPlan, canceledAt);
        return SubscriptionResponse.fromCanceled(activePlan, canceledAt);
    }

    /**
     * 사용자 접근 시 만기 도래한 예약 플랜 전환 및 자동 갱신을 행 잠금 아래 즉시 수렴한다.
     * 저빈도 유지보수 Job과의 동시 실행은 PESSIMISTIC_WRITE + 월간 크레딧 lastMonthlyGrantPlanId로 직렬화·멱등 보장된다.
     */
    private void reconcileDueSubscriptionForUser(Long userId) {
        LocalDateTime now = nowInBillingZone();
        try {
            boolean transitioned = userPlanRepository.findDueScheduledChangeByUserIdForUpdate(userId, now)
                    .filter(plan -> isDueScheduledChange(plan, now))
                    .map(plan -> {
                        applyDuePlanChange(plan);
                        return true;
                    })
                    .orElse(false);
            if (!transitioned) {
                userPlanRepository.findDueAutoRenewByUserIdForUpdate(userId, now)
                        .filter(plan -> isDueAutoRenew(plan, now))
                        .ifPresent(plan -> applyAutoRenew(plan, now));
            }
        } catch (DataIntegrityViolationException e) {
            log.warn("사용자별 만료 구독 수렴 충돌 감지: userId={}", userId, e);
            throw new BusinessException(ErrorCode.USER4092);
        }
    }

    private void applyDuePlanChange(UserPlan duePlan) {
        if (duePlan.getId() == null) {
            return;
        }

        PlanType nextPlanType = resolveNextPlanType(duePlan);
        LocalDateTime transitionAt = duePlan.getExpiredAt() != null ? duePlan.getExpiredAt() : nowInBillingZone();

        duePlan.deactivate();
        userPlanRepository.flush();

        UserPlan nextPlan = buildNextActivePlan(duePlan.getUser(), nextPlanType, transitionAt);
        UserPlan savedNextPlan = userPlanRepository.save(nextPlan);
        userPlanRepository.flush();

        // 유료 플랜으로 전환 시 월간 크레딧 부여
        if (nextPlanType != PlanType.FREE) {
            creditBalanceService.grantMonthlyCredit(
                    duePlan.getUser().getId(),
                    nextPlanType,
                    savedNextPlan.getId(),
                    nextPlanType.getMonthlyCreditLimit()
            );
        }
    }

    private boolean processDuePlanTransitionInNewTransaction(Long duePlanId, LocalDateTime now) {
        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        try {
            return Boolean.TRUE.equals(transactionTemplate.execute(status ->
                    userPlanRepository.findByIdWithLock(duePlanId)
                            .filter(plan -> isDueScheduledChange(plan, now))
                            .map(plan -> {
                                applyDuePlanChange(plan);
                                return true;
                            })
                            .orElse(false)
            ));
        } catch (DataIntegrityViolationException e) {
            log.warn("예약 플랜 전환 충돌 감지: userPlanId={}", duePlanId, e);
            return false;
        } catch (RuntimeException e) {
            log.warn("예약 플랜 전환 처리 실패: userPlanId={}", duePlanId, e);
            return false;
        }
    }

    private boolean isDueScheduledChange(UserPlan plan, LocalDateTime now) {
        return Boolean.TRUE.equals(plan.getIsActive())
                && plan.getCanceledAt() != null
                && plan.getExpiredAt() != null
                && !plan.getExpiredAt().isAfter(now);
    }

    private boolean isDueAutoRenew(UserPlan plan, LocalDateTime now) {
        return Boolean.TRUE.equals(plan.getIsActive())
                && plan.getCanceledAt() == null
                && plan.getExpiredAt() != null
                && !plan.getExpiredAt().isAfter(now)
                && plan.getPlanType() != PlanType.FREE;
    }

    private boolean processAutoRenewInNewTransaction(Long planId, LocalDateTime now) {
        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        try {
            return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
                UserPlan oldPlan = userPlanRepository.findByIdWithLock(planId)
                        .filter(plan -> isDueAutoRenew(plan, now))
                        .orElse(null);

                if (oldPlan == null) {
                    return false;
                }

                applyAutoRenew(oldPlan, now);
                return true;
            }));
        } catch (DataIntegrityViolationException e) {
            log.warn("자동 갱신 충돌 감지: userPlanId={}", planId, e);
            return false;
        } catch (RuntimeException e) {
            log.warn("자동 갱신 처리 실패: userPlanId={}", planId, e);
            return false;
        }
    }

    private void applyAutoRenew(UserPlan oldPlan, LocalDateTime now) {
        if (oldPlan.getId() == null || oldPlan.getPlanType() == PlanType.FREE) {
            return;
        }

        PlanType planType = oldPlan.getPlanType();
        User user = oldPlan.getUser();
        LocalDateTime renewalStartAt = oldPlan.getExpiredAt() != null ? oldPlan.getExpiredAt() : now;

        // 1. 기존 플랜 비활성화
        oldPlan.deactivate();
        userPlanRepository.flush();

        // 2. 같은 플랜으로 새 플랜 생성 (1개월 연장)
        UserPlan newPlan = buildNextActivePlan(user, planType, renewalStartAt);
        UserPlan savedPlan = userPlanRepository.save(newPlan);
        userPlanRepository.flush();

        // 3. 월간 크레딧 부여
        creditBalanceService.grantMonthlyCredit(
                user.getId(),
                planType,
                savedPlan.getId(),
                planType.getMonthlyCreditLimit()
        );

        log.info("자동 갱신 완료: userId={}, planType={}, oldPlanId={}, newPlanId={}, renewalStartAt={}",
                user.getId(), planType, oldPlan.getId(), savedPlan.getId(), renewalStartAt);
    }

    private UserPlan buildNextActivePlan(User user, PlanType planType, LocalDateTime startedAt) {
        if (planType == PlanType.FREE) {
            return UserPlan.builder()
                    .user(user)
                    .planType(PlanType.FREE)
                    .isActive(true)
                    .build();
        }

        return UserPlan.builder()
                .user(user)
                .planType(planType)
                .startedAt(startedAt)
                .expiredAt(startedAt.plusMonths(1))
                .isActive(true)
                .build();
    }

    private PlanType resolveNextPlanType(UserPlan userPlan) {
        return userPlan.getNextPlanType() != null ? userPlan.getNextPlanType() : PlanType.FREE;
    }

    private int calculateImmediateGrantAmount(PlanType currentPlanType, PlanType targetPlanType) {
        int currentMonthlyCredit = currentPlanType != null ? currentPlanType.getMonthlyCreditLimit() : 0;
        int targetMonthlyCredit = targetPlanType.getMonthlyCreditLimit();
        return Math.max(0, targetMonthlyCredit - currentMonthlyCredit);
    }

    private UserPlan createDefaultFreePlan(User user) {
        return UserPlan.builder()
                .user(user)
                .planType(PlanType.FREE)
                .isActive(true)
                .build();
    }

    private LocalDateTime nowInBillingZone() {
        return ZonedDateTime.now(BILLING_ZONE).toLocalDateTime();
    }
}
