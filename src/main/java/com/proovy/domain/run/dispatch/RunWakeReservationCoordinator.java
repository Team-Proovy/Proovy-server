package com.proovy.domain.run.dispatch;

import com.proovy.domain.run.admission.RunAdmissionRejectedException;
import com.proovy.domain.run.dispatch.RunDispatchReservationStore.AcquireResult;
import com.proovy.domain.run.dispatch.RunDispatchReservationStore.AdvanceResult;
import com.proovy.domain.run.dispatch.RunDispatchReservationStore.Reservation;
import com.proovy.domain.run.dispatch.RunDispatchReservationStore.ReservationFence;
import com.proovy.domain.run.dispatch.RunWakeQueue.CreateOutcome;
import com.proovy.domain.run.dispatch.RunWakeQueue.GetOutcome;
import com.proovy.global.response.ErrorCode;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * 사전 커밋 지연 wake 예약 조정자(task 2.38).
 * admission(PENDING) 또는 cancel(CANCELING) 커밋 <b>이전</b>에 Cloud Tasks 지연 태스크가 큐에 살아 있음을
 * 양의 증거({@link CreateOutcome#CREATED} 또는 {@link GetOutcome#LIVE})로 입증한다.
 * <ul>
 *   <li>이미 COMMITTED인 동일 binding이면 큐 호출 없이 기존 run replay를 허용한다.</li>
 *   <li>{@code ALREADY_EXISTS}나 모호한 응답은 반드시 {@code getTask}로 생존을 확인한다. {@code NOT_FOUND}(tombstone 포함)면
 *       현재 세대를 닫고 한도({@code maxGenerations}) 안에서 새 세대·새 태스크 이름을 발급해 재시도한다.</li>
 *   <li>생존을 입증하지 못하면 차감·run 커밋 없이 {@link RunDispatchUnavailableException}(503)을 던진다.</li>
 * </ul>
 */
@Slf4j
@Component
public class RunWakeReservationCoordinator {

    public record ProvenWake(boolean alreadyCommitted, UUID runId, ReservationFence fence) {
        public static ProvenWake committed(UUID runId) {
            return new ProvenWake(true, runId, null);
        }

        public static ProvenWake ready(Reservation reservation) {
            return new ProvenWake(false, reservation.runId(),
                    new ReservationFence(reservation.reservationId(), reservation.operation(),
                            reservation.runId(), reservation.generation()));
        }
    }

    private final RunDispatchProperties properties;
    private final RunDispatchReservationStore store;
    private final RunWakeQueue queue;

    public RunWakeReservationCoordinator(
            RunDispatchProperties properties,
            RunDispatchReservationStore store,
            RunWakeQueue queue) {
        this.properties = properties;
        this.store = store;
        this.queue = queue;
    }

    public boolean isCloudTasksEnabled() {
        return properties.isCloudTasks();
    }

    /**
     * {@code ADMIT_RUN} 사전 커밋 지연 wake를 예약하고 생존을 입증한다.
     * 호출자는 사전에 인증·권한·requestId replay·Note·ActiveRun·rateLimit·잔액 검사를 마친 뒤 부른다.
     */
    public ProvenWake reserveForAdmission(long userId, String requestId, String requestFingerprint) {
        return reserveAndProve(RunWakeOperation.ADMIT_RUN, requestId, userId, null, requestFingerprint);
    }

    /**
     * {@code CANCEL_RUN} 사전 커밋 지연 wake를 예약하고 생존을 입증한다.
     */
    public ProvenWake reserveForCancel(long userId, UUID runId) {
        return reserveAndProve(RunWakeOperation.CANCEL_RUN, runId.toString(), userId, runId, null);
    }

    public void releaseUncommitted(ReservationFence fence) {
        if (fence != null) {
            closeIfOpenBestEffort(fence.reservationId(), fence.generation());
        }
    }

    private void closeIfOpenBestEffort(UUID reservationId, int generation) {
        try {
            store.closeIfOpen(reservationId, generation);
        } catch (RuntimeException e) {
            // cleanup UPDATE 경합(55P03 등)이 원래 503 또는 도메인 거절 응답을 500으로 가리지 않게 한다.
            // DB commit_expires_at 만료 펜스가 OPEN 행을 안전하게 닫는다.
            log.warn("best-effort closeIfOpen failed (deferred to commit-window expiry fence): reservationId={}, gen={}, cause={}",
                    reservationId, generation, e.getClass().getSimpleName());
        }
    }

    private ProvenWake reserveAndProve(
            RunWakeOperation operation,
            String bindingKey,
            long userId,
            UUID candidateRunId,
            String requestFingerprint) {
        Reservation reservation = acquireInitial(operation, bindingKey, userId, candidateRunId, requestFingerprint);
        if (reservation.state() == RunDispatchReservationStore.State.COMMITTED) {
            return ProvenWake.committed(reservation.runId());
        }

        while (true) {
            RunWakePayload payload = new RunWakePayload(
                    reservation.reservationId(), reservation.runId(),
                    reservation.operation(), reservation.generation());
            java.time.Duration wakeDelay = reservation.operation() == RunWakeOperation.CANCEL_RUN
                    ? properties.cancelWakeDelay()
                    : properties.initialWakeDelay();
            CreateOutcome created = queue.createDelayedTask(reservation.taskName(), payload, wakeDelay);

            if (created == CreateOutcome.CREATED) {
                log.debug("proven live wake task (created): reservationId={}, op={}, gen={}",
                        reservation.reservationId(), operation, reservation.generation());
                return ProvenWake.ready(reservation);
            }

            if (created == CreateOutcome.UNAVAILABLE) {
                closeIfOpenBestEffort(reservation.reservationId(), reservation.generation());
                throw new RunDispatchUnavailableException("wake queue unavailable before commit");
            }

            // ALREADY_EXISTS 또는 AMBIGUOUS: 반드시 getTask로 정확한 이름의 생존 태스크를 확인한다.
            GetOutcome lookup = queue.getTask(reservation.taskName());
            if (lookup == GetOutcome.LIVE) {
                log.debug("proven live wake task (getTask LIVE): reservationId={}, op={}, gen={}",
                        reservation.reservationId(), operation, reservation.generation());
                return ProvenWake.ready(reservation);
            }

            if (lookup == GetOutcome.NOT_FOUND) {
                // tombstone(409 + 404) 또는 미생성: 닫힌 이름은 절대 재사용하지 않고 사용자 쿼터 잠금 아래 새 세대를 발급한다.
                AdvanceResult advanced;
                try {
                    advanced = store.advanceGeneration(
                            reservation.reservationId(), reservation.generation(), properties.queuePath(),
                            properties.commitWindow(), properties.maxGenerations(),
                            properties.maxOpenReservationsPerUser());
                } catch (RuntimeException e) {
                    if (RunDispatchReservationStore.isLockTimeout(e)) {
                        throw new RunDispatchUnavailableException("wake reservation lock timed out");
                    }
                    throw e;
                }
                switch (advanced.status()) {
                    case ALREADY_COMMITTED -> {
                        return ProvenWake.committed(advanced.reservation().runId());
                    }
                    case QUOTA_EXCEEDED -> throw RunAdmissionRejectedException.rateLimited(
                            Math.max(1L, properties.commitWindow().toSeconds()));
                    case EXHAUSTED_OR_STALE ->
                            throw new RunDispatchUnavailableException("wake reservation generations exhausted");
                    case ADVANCED -> reservation = advanced.reservation();
                }
                continue;
            }

            // UNRESOLVED: 생존 여부를 확정할 수 없으므로 절대 커밋·차감하지 않고 503으로 돌려준다.
            throw new RunDispatchUnavailableException("wake task liveness unresolved before commit");
        }
    }

    private Reservation acquireInitial(
            RunWakeOperation operation,
            String bindingKey,
            long userId,
            UUID candidateRunId,
            String requestFingerprint) {
        AcquireResult result;
        try {
            result = store.acquireOrReuse(operation, bindingKey, userId, candidateRunId, requestFingerprint,
                    properties.queuePath(), properties.commitWindow(),
                    properties.maxGenerations(), properties.maxOpenReservationsPerUser());
        } catch (DataIntegrityViolationException race) {
            // 동시 최초 INSERT 경합: 재조회해 승자 행을 검사한다.
            try {
                result = store.acquireOrReuse(operation, bindingKey, userId, candidateRunId, requestFingerprint,
                        properties.queuePath(), properties.commitWindow(),
                        properties.maxGenerations(), properties.maxOpenReservationsPerUser());
            } catch (RuntimeException e) {
                if (RunDispatchReservationStore.isLockTimeout(e)) {
                    throw new RunDispatchUnavailableException("wake reservation lock timed out");
                }
                throw e;
            }
        } catch (RuntimeException e) {
            if (RunDispatchReservationStore.isLockTimeout(e)) {
                throw new RunDispatchUnavailableException("wake reservation lock timed out");
            }
            throw e;
        }
        return switch (result.status()) {
            case OPEN_READY, ALREADY_COMMITTED -> result.reservation();
            case CONFLICT_FINGERPRINT_OR_USER -> throw RunAdmissionRejectedException.of(ErrorCode.RUN4092);
            case QUOTA_EXCEEDED -> throw RunAdmissionRejectedException.rateLimited(
                    Math.max(1L, properties.commitWindow().toSeconds()));
            case GENERATION_EXHAUSTED ->
                    throw new RunDispatchUnavailableException("wake reservation generations exhausted");
        };
    }
}
