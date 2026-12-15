package com.proovy.domain.run.cancel;

import com.proovy.domain.run.cancel.RunCancelStore.LockedRun;
import com.proovy.domain.run.contract.CancelOutcome;
import com.proovy.domain.run.contract.PublicRunStatus;
import com.proovy.domain.run.contract.RunCancelResult;
import com.proovy.domain.run.dispatch.RunDispatchReservationStore;
import com.proovy.domain.run.dispatch.RunDispatchReservationStore.ReservationFence;
import com.proovy.domain.run.dispatch.RunDispatchUnavailableException;
import com.proovy.domain.run.dispatch.RunWakeReservationCoordinator;
import com.proovy.domain.run.dispatch.RunWakeReservationCoordinator.ProvenWake;
import com.proovy.domain.run.entity.AiRunStatus;
import com.proovy.domain.run.entity.RunCancelCause;
import com.proovy.domain.run.stream.RunReadService;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.response.ErrorCode;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 사용자 명시적 취소 {@code POST /api/ai-runs/{runId}/cancel}(task 1.84). 판정 순서는 browser-run-v1 {@code cancel/cases.json}
 * precedence다: 인증(filter) → body 있음 RUN4001(run 조회 전) → run 접근 RUN4041 → 상태.
 * <ul>
 *   <li>PENDING: 즉시 CANCELED + 한 번 보상, 같은 transaction. Brain을 부르지 않는다(claim과는 하나만 이긴다).</li>
 *   <li>RUNNING·RETRYING: CANCELING + {@code run.canceling}. commit 뒤 {@link RunCancelFinalizer}가 Brain cancel·정리 확인 또는
 *       안전 timeout 뒤 CANCELED로 확정한다. 차감은 유지된다.</li>
 *   <li>CANCELING: {@code already_canceling}, terminal: {@code already_terminal}(멱등, 아무것도 바꾸지 않는다).</li>
 * </ul>
 * 브라우저 연결 단절은 취소가 아니다 — 취소는 이 경로뿐이다. 취소 뒤 자동 재실행·서버 queue·draft 전송은 없다.
 */
@Service
public class RunCancelService {

    private final RunReadService reads;
    private final RunCancelStore store;
    private final RunCancelFinalizer finalizer;
    private final RunWakeReservationCoordinator wakeCoordinator;
    private final RunDispatchReservationStore reservationStore;

    public RunCancelService(RunReadService reads, RunCancelStore store, RunCancelFinalizer finalizer) {
        this(reads, store, finalizer, null, null);
    }

    @Autowired
    public RunCancelService(
            RunReadService reads,
            RunCancelStore store,
            RunCancelFinalizer finalizer,
            ObjectProvider<RunWakeReservationCoordinator> wakeCoordinator,
            ObjectProvider<RunDispatchReservationStore> reservationStore) {
        this.reads = reads;
        this.store = store;
        this.finalizer = finalizer;
        this.wakeCoordinator = wakeCoordinator == null ? null : wakeCoordinator.getIfAvailable();
        this.reservationStore = reservationStore == null ? null : reservationStore.getIfAvailable();
    }

    private record Decision(PublicRunStatus status, CancelOutcome outcome, boolean canceling,
                            boolean needsWakeReservation) {
    }

    /**
     * @param body 요청 body 원문. 비어 있지 않은 body는 어떤 내용이든 RUN4001이다(cancel은 body가 없다, `{}`도 거부)
     */
    public RunCancelResult cancel(long userId, String runId, String body) {
        if (body != null) {
            throw new BusinessException(ErrorCode.RUN4001);
        }
        // 공개 경로의 접근 규칙(1.86): 소문자 UUID·소유자·Note ACTIVE. 없음·타인·삭제 중은 같은 RUN4041이다.
        if (reads.accessibleRun(userId, runId).isEmpty()) {
            throw new BusinessException(ErrorCode.RUN4041);
        }
        UUID id = UUID.fromString(runId);
        boolean cloudTasks = wakeCoordinator != null && wakeCoordinator.isCloudTasksEnabled();
        if (!cloudTasks) {
            Decision decision = applyCancelTransaction(userId, id, null, false);
            if (decision.canceling()) {
                // commit 뒤: Brain 호출은 transaction 밖이다. 실패해도 주기 확인이 이어받는다.
                finalizer.wake(id);
            }
            return new RunCancelResult(id.toString(), decision.status(), decision.outcome());
        }

        // cloud-tasks 모드: PENDING은 큐 없이 원자적 CANCELED 확정, RUNNING|RETRYING은 사전 CANCEL_RUN wake 예약 뒤 CANCELING 커밋.
        return cancelCloudTasks(userId, id, RunCancelCause.USER_REQUESTED, true);
    }

    /**
     * 자산 삭제(S13 {@code DELETING} 전환) 유발 취소 경로(P1#5).
     * 사용자 취소와 동일한 사전 커밋 {@code CANCEL_RUN} wake 예약·DB clock 펜스·{@code PENDING} 0-큐 원자 확정 규칙을 따른다.
     * (기존 hard-delete 경로는 {@code RunAssetDeletionGuard}의 {@code ASSET4092} 정책을 유지하며,
     * 향후 S13 soft-deleting 전환 시 이 메서드가 영속 취소 트리거로 사용된다.)
     */
    public RunCancelResult cancelForAssetDeletion(long ownerUserId, UUID runId) {
        boolean cloudTasks = wakeCoordinator != null && wakeCoordinator.isCloudTasksEnabled();
        if (!cloudTasks) {
            Decision decision = applyCancelTransaction(ownerUserId, runId, RunCancelCause.ASSET_DELETING,
                    null, false, false, false);
            if (decision.canceling()) {
                finalizer.wake(runId);
            }
            return new RunCancelResult(runId.toString(), decision.status(), decision.outcome());
        }
        return cancelCloudTasks(ownerUserId, runId, RunCancelCause.ASSET_DELETING, false);
    }

    private RunCancelResult cancelCloudTasks(long userId, UUID id, RunCancelCause cause, boolean requireActiveNote) {
        Decision quick;
        try {
            quick = applyCancelTransaction(userId, id, cause, null, true, true, requireActiveNote);
        } catch (RuntimeException e) {
            if (RunDispatchReservationStore.isLockTimeout(e)) {
                throw new RunDispatchUnavailableException("cancel classification lock timed out");
            }
            throw e;
        }
        if (!quick.needsWakeReservation()) {
            return new RunCancelResult(id.toString(), quick.status(), quick.outcome());
        }
        ProvenWake proven = wakeCoordinator.reserveForCancel(userId, id);
        ReservationFence fence = proven.alreadyCommitted() ? null : proven.fence();
        try {
            Decision decision = applyCancelTransaction(userId, id, cause, fence, false, true, requireActiveNote);
            if (decision.outcome() != CancelOutcome.ACCEPTED || decision.status() != PublicRunStatus.CANCELING) {
                wakeCoordinator.releaseUncommitted(fence);
            }
            return new RunCancelResult(id.toString(), decision.status(), decision.outcome());
        } catch (RuntimeException e) {
            if (!(e instanceof RunDispatchUnavailableException)) {
                wakeCoordinator.releaseUncommitted(fence);
            }
            if (RunDispatchReservationStore.isLockTimeout(e)) {
                throw new RunDispatchUnavailableException("cancel commit lock timed out");
            }
            throw e;
        }
    }

    private Decision applyCancelTransaction(long userId, UUID id, ReservationFence cancelFence,
                                            boolean deferRunningForWake) {
        return applyCancelTransaction(userId, id, RunCancelCause.USER_REQUESTED, cancelFence,
                deferRunningForWake, cancelFence != null, true);
    }

    private Decision applyCancelTransaction(long userId, UUID id, RunCancelCause cause,
                                            ReservationFence cancelFence, boolean deferRunningForWake,
                                            boolean applyLockTimeout, boolean requireActiveNote) {
        return store.inTransactions(() -> {
            if (applyLockTimeout && reservationStore != null) {
                reservationStore.applyLocalLockTimeout(RunDispatchReservationStore.DEFAULT_LOCK_TIMEOUT);
            }
            // 사전 조회와 잠금 사이에 Note 삭제가 시작됐으면 공개 경로는 없는 run과 같다
            LockedRun run = store.lock(id)
                    .filter(locked -> locked.userId() == userId && (!requireActiveNote || locked.noteActive()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.RUN4041));
            return switch (run.status()) {
                case PENDING -> {
                    store.cancelPending(run, cause);
                    yield new Decision(PublicRunStatus.CANCELED, CancelOutcome.ACCEPTED, false, false);
                }
                case RUNNING, RETRYING -> {
                    if (deferRunningForWake) {
                        yield new Decision(PublicRunStatus.CANCELING, CancelOutcome.ACCEPTED, false, true);
                    }
                    if (cancelFence != null && (reservationStore == null
                            || reservationStore.commitInCurrentTransactionReturningDbClock(cancelFence).isEmpty())) {
                        throw new RunDispatchUnavailableException(
                                "cancel wake reservation expired or closed before CANCELING commit");
                    }
                    store.markCanceling(run, cause);
                    yield new Decision(PublicRunStatus.CANCELING, CancelOutcome.ACCEPTED, true, false);
                }
                case CANCELING -> new Decision(PublicRunStatus.CANCELING, CancelOutcome.ALREADY_CANCELING, true, false);
                case COMPLETED, FAILED, CANCELED ->
                        new Decision(PublicRunStatus.from(run.status()), CancelOutcome.ALREADY_TERMINAL, false, false);
            };
        });
    }
}
