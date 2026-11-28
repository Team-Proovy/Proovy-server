package com.proovy.domain.run.dispatch;

import com.proovy.domain.run.cancel.RunCancelFinalizer;
import com.proovy.domain.run.coordinator.RunClaimStore;
import com.proovy.domain.run.coordinator.RunCoordinator;
import com.proovy.domain.run.coordinator.RunCoordinatorProperties;
import com.proovy.domain.run.dispatch.RunDispatchReservationStore.WorkerInspection;
import com.proovy.domain.run.dispatch.RunDispatchReservationStore.WorkerInspectionOutcome;
import com.proovy.domain.run.entity.AiRunStatus;
import com.proovy.domain.run.terminal.RunTerminalService;
import com.proovy.domain.run.terminal.TerminalSettlement;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Cloud Tasks 지연 wake 수신 처리기(task 2.38).
 * <p>
 * 불변식:
 * <ul>
 *   <li>요청 본문은 불투명 {@link RunWakePayload}뿐이며 어떠한 사용자 권한도 부여하지 않는다. 실제 run과 상태는 DB에서만 읽는다.</li>
 *   <li>예약이 아직 OPEN이고 commit window 안이면 503(재시도). 만료 후에는 원자적으로 CLOSED 전환 뒤 Brain 호출 없이 200 ACK.</li>
 *   <li>예약이 COMMITTED이면 run이 <b>terminal(COMPLETED|FAILED|CANCELED)</b>에 도달할 때만 200 ACK한다.</li>
 *   <li>비terminal 상태(진행 중 live lease, 슬롯 포화, 일시 오류, OBSOLETE, CANCELING 미확정)는 절대 200으로 삼키지 않고
 *       429(슬롯 포화) 또는 503(재시도)으로 반환해 Cloud Tasks 책임을 유지한다.</li>
 * </ul>
 */
@Slf4j
@Service
public class InternalRunWorkerService {

    public record WakeHttpResult(HttpStatus status, String outcome, UUID runId) {
    }

    public record RepairSummary(
            int expiredDeadlines,
            int cancelingChecked,
            int closedOrphanReservations,
            int runtimeCleanupsCompleted) {
    }

    private record RunSnapshotRow(AiRunStatus status, int attempt, boolean deadlinePassed,
                                  boolean leaseExpired, boolean runtimeCleanupReserved) {
    }

    private final RunDispatchReservationStore reservationStore;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<RunCoordinator> coordinatorProvider;
    private final ObjectProvider<RunCoordinatorProperties> coordinatorPropertiesProvider;
    private final ObjectProvider<RunClaimStore> claimStoreProvider;
    private final RunTerminalService terminalService;
    private final RunCancelFinalizer cancelFinalizer;
    private final RunRuntimeCleanupService runtimeCleanupService;

    public InternalRunWorkerService(
            RunDispatchReservationStore reservationStore,
            JdbcTemplate jdbc,
            ObjectProvider<RunCoordinator> coordinatorProvider,
            ObjectProvider<RunCoordinatorProperties> coordinatorPropertiesProvider,
            ObjectProvider<RunClaimStore> claimStoreProvider,
            RunTerminalService terminalService,
            RunCancelFinalizer cancelFinalizer,
            RunRuntimeCleanupService runtimeCleanupService) {
        this.reservationStore = reservationStore;
        this.jdbc = jdbc;
        this.coordinatorProvider = coordinatorProvider;
        this.coordinatorPropertiesProvider = coordinatorPropertiesProvider;
        this.claimStoreProvider = claimStoreProvider;
        this.terminalService = terminalService;
        this.cancelFinalizer = cancelFinalizer;
        this.runtimeCleanupService = runtimeCleanupService;
    }

    public WakeHttpResult handleWake(RunWakePayload payload) {
        WorkerInspection inspection = reservationStore.inspectForWorker(payload);
        if (inspection.outcome() == WorkerInspectionOutcome.CLOSED_OR_STALE_ACK) {
            log.info("wake acknowledged without execution (closed or stale): reservationId={}, op={}, gen={}",
                    payload.reservationId(), payload.operation(), payload.generation());
            return new WakeHttpResult(HttpStatus.OK, "CLOSED_OR_STALE", inspection.runId());
        }
        if (inspection.outcome() == WorkerInspectionOutcome.STILL_OPEN_RETRY) {
            log.info("wake deferred while reservation commit window is open: reservationId={}, op={}, gen={}",
                    payload.reservationId(), payload.operation(), payload.generation());
            return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "RESERVATION_OPEN", inspection.runId());
        }

        UUID runId = inspection.runId();
        return switch (inspection.operation()) {
            case ADMIT_RUN -> handleAdmitRun(runId);
            case CANCEL_RUN -> handleCancelRun(runId);
        };
    }

    private WakeHttpResult handleCancelRun(UUID runId) {
        Optional<RunSnapshotRow> found = readRun(runId);
        if (found.isEmpty()) {
            return ackDeletedRunWithCleanupHandoff(runId);
        }
        if (found.get().status().isTerminal()) {
            return ackTerminalWithCleanupHandoff(runId, found.get(), "TERMINAL");
        }
        if (found.get().status() == AiRunStatus.CANCELING) {
            cancelFinalizer.checkRun(runId);
            Optional<RunSnapshotRow> after = readRun(runId);
            if (after.isEmpty()) {
                return ackDeletedRunWithCleanupHandoff(runId);
            }
            if (after.get().status().isTerminal()) {
                return ackTerminalWithCleanupHandoff(runId, after.get(), "CANCELED");
            }
            return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "CANCELING_PENDING", runId);
        }
        // 아직 CANCELING이 아니지만 비terminal이면 책임을 내려놓지 않고 재시도한다.
        return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "NONTERMINAL_" + found.get().status(), runId);
    }

    private WakeHttpResult handleAdmitRun(UUID runId) {
        Optional<RunSnapshotRow> found = readRun(runId);
        if (found.isEmpty()) {
            return ackDeletedRunWithCleanupHandoff(runId);
        }
        if (found.get().status().isTerminal()) {
            return ackTerminalWithCleanupHandoff(runId, found.get(), "TERMINAL");
        }
        RunSnapshotRow row = found.get();

        // CANCELING은 원래의 ADMIT_RUN wake도 끝까지 책임을 유지한다(자산 삭제 유발 취소 등 포함).
        if (row.status() == AiRunStatus.CANCELING) {
            return handleCancelRun(runId);
        }

        // 불변 3분 request_deadline_at 만료: 새 solve 없이 즉시 expireDeadline 확정 후 cleanup 인계 확인 뒤 200 ACK.
        if (row.deadlinePassed()) {
            terminalService.expireDeadline(runId);
            Optional<RunSnapshotRow> after = readRun(runId);
            if (after.isEmpty()) {
                return ackDeletedRunWithCleanupHandoff(runId);
            }
            if (after.get().status().isTerminal()) {
                return ackTerminalWithCleanupHandoff(runId, after.get(), "EXPIRED");
            }
            return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "EXPIRE_RETRY", runId);
        }

        RunCoordinator coordinator = coordinatorProvider.getIfAvailable();
        if (coordinator == null) {
            return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "COORDINATOR_UNAVAILABLE", runId);
        }

        RunCoordinator.WakeExecutionOutcome outcome = coordinator.executeSynchronouslyForWake(runId);
        // 실행 결과를 본 뒤 DB의 실제 최종 상태를 다시 확인한다 — 비terminal 또는 cleanup 인계 미완료면 절대 200을 반환하지 않는다.
        Optional<RunSnapshotRow> after = readRun(runId);
        if (after.isEmpty()) {
            return ackDeletedRunWithCleanupHandoff(runId);
        }
        if (after.get().status().isTerminal()) {
            return ackTerminalWithCleanupHandoff(runId, after.get(), "SETTLED");
        }
        if (after.get().status() == AiRunStatus.CANCELING) {
            // 실행 도중 취소로 전환됐다면 즉시 한 번 확인하고 미확정이면 503으로 wake를 유지한다.
            cancelFinalizer.checkRun(runId);
            Optional<RunSnapshotRow> postCancel = readRun(runId);
            if (postCancel.isEmpty()) {
                return ackDeletedRunWithCleanupHandoff(runId);
            }
            if (postCancel.get().status().isTerminal()) {
                return ackTerminalWithCleanupHandoff(runId, postCancel.get(), "CANCELED");
            }
            return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "CANCELING_PENDING", runId);
        }
        if (outcome == RunCoordinator.WakeExecutionOutcome.SATURATED) {
            return new WakeHttpResult(HttpStatus.TOO_MANY_REQUESTS, "SATURATED", runId);
        }
        return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, outcome.name(), runId);
    }

    /**
     * Note/User hard-delete cascade로 {@code ai_runs}가 제거된 경우의 ACK 경계 처리(Slice B3 P1#2):
     * V12 {@code BEFORE DELETE ON ai_runs} 트리거가 {@code attempt >= 1} run을 cascade 바깥
     * {@code run_runtime_cleanup_outbox}에 보존한다. 미완료 outbox 행이 있으면 기존 영속 wake 안에서
     * {@link RunRuntimeCleanupService#tryCleanupRun}을 구동하고, 아직 기한 미도래(비terminal 삭제의 deadline 대기)나
     * {@code PROTECTED}/장애면 503으로 재시도해 수동 /repair 없이도 끝까지 Brain cleanup을 완료한다.
     */
    private WakeHttpResult ackDeletedRunWithCleanupHandoff(UUID runId) {
        try {
            if (runtimeCleanupService != null && runtimeCleanupService.hasDurableCleanupRecord(runId)) {
                if (runtimeCleanupService.hasPendingCleanupRecord(runId)) {
                    RunRuntimeCleanupService.RunCleanupResult res = runtimeCleanupService.tryCleanupRun(runId);
                    return switch (res) {
                        case COMPLETED, ALREADY_COMPLETED ->
                                new WakeHttpResult(HttpStatus.OK, "DELETED_CLEANUP_COMPLETED", runId);
                        case NOT_DUE_YET ->
                                new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "DELETED_CLEANUP_NOT_DUE_RETRY", runId);
                        case DEFERRED ->
                                new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "DELETED_CLEANUP_DEFERRED_RETRY", runId);
                    };
                }
                return new WakeHttpResult(HttpStatus.OK, "DELETED_CLEANUP_ALREADY_COMPLETED", runId);
            }
            return new WakeHttpResult(HttpStatus.OK, "DELETED_NO_CLEANUP", runId);
        } catch (RuntimeException e) {
            log.warn("deleted run cleanup outbox check failed before ACK: runId={}, cause={}",
                    runId, e.getClass().getSimpleName());
            return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "CLEANUP_HANDOFF_RETRY", runId);
        }
    }

    /**
     * terminal ACK 경계 불변식(P1#3 / Slice B3 P1#2): {@code attempt >= 1}인 terminal run은
     * {@code runtime_cleanup_at}과 cascade 독립 {@code run_runtime_cleanup_outbox} 기록을 검증·복구한 뒤,
     * 미완료 outbox가 남아 있으면 기존 영속 wake 안에서 실제 Brain cleanup 소비를 구동한다.
     * {@code PROTECTED}/장애/미도래면 503을 반환해 수동 /repair 없이도 Cloud Tasks 재시도로 자동 수렴한다.
     */
    private WakeHttpResult ackTerminalWithCleanupHandoff(UUID runId, RunSnapshotRow row, String okOutcome) {
        boolean needsHandoff = row.attempt() >= 1 && (!row.runtimeCleanupReserved()
                || (runtimeCleanupService != null && !runtimeCleanupService.hasDurableCleanupRecord(runId)));
        if (needsHandoff) {
            RunClaimStore claims = claimStoreProvider.getIfAvailable();
            if (claims == null) {
                log.warn("terminal cleanup handoff unavailable (missing claim store): runId={}", runId);
                return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "CLEANUP_HANDOFF_RETRY", runId);
            }
            try {
                RunCoordinatorProperties props = coordinatorPropertiesProvider.getIfAvailable();
                Duration delay = props == null ? Duration.ZERO : props.runtimeCleanupDelay();
                claims.reserveRuntimeCleanup(runId, delay);
            } catch (RuntimeException e) {
                log.warn("terminal cleanup handoff failed before ACK: runId={}, cause={}", runId,
                        e.getClass().getSimpleName());
                return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "CLEANUP_HANDOFF_RETRY", runId);
            }
            Optional<RunSnapshotRow> verified = readRun(runId);
            if (verified.isEmpty()) {
                return ackDeletedRunWithCleanupHandoff(runId);
            }
            boolean stillMissing = verified.get().attempt() >= 1 && (!verified.get().runtimeCleanupReserved()
                    || (runtimeCleanupService != null && !runtimeCleanupService.hasDurableCleanupRecord(runId)));
            if (stillMissing) {
                return new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "CLEANUP_HANDOFF_RETRY", runId);
            }
        }
        if (row.attempt() >= 1 && runtimeCleanupService != null && runtimeCleanupService.hasPendingCleanupRecord(runId)) {
            RunRuntimeCleanupService.RunCleanupResult res = runtimeCleanupService.tryCleanupRun(runId);
            return switch (res) {
                case COMPLETED, ALREADY_COMPLETED -> new WakeHttpResult(HttpStatus.OK, okOutcome, runId);
                case NOT_DUE_YET -> new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "CLEANUP_NOT_DUE_RETRY", runId);
                case DEFERRED -> new WakeHttpResult(HttpStatus.SERVICE_UNAVAILABLE, "CLEANUP_DEFERRED_RETRY", runId);
            };
        }
        return new WakeHttpResult(HttpStatus.OK, okOutcome, runId);
    }

    /**
     * 큐·DB·플랫폼 장애 뒤 인증된 운영자/복구 호출({@code POST /internal/v1/worker/runs/repair}).
     * 기한이 지난 적격 run을 {@code expireDeadline}으로 정산하고, 잔여 {@code CANCELING}을 확인하며,
     * 만료된 미커밋 고아 예약을 닫는다(실행 예산 연장·신규 풀이 시작 금지).
     */
    public RepairSummary repairOverdueAndStuck(int limit) {
        int bounded = Math.max(1, Math.min(limit, 100));
        int expired = 0;
        var overdue = jdbc.queryForList("""
                SELECT run_id FROM ai_runs
                WHERE status IN ('PENDING', 'RUNNING', 'RETRYING') AND request_deadline_at <= now()
                ORDER BY request_deadline_at
                LIMIT ?
                """, UUID.class, bounded);
        RunClaimStore claims = claimStoreProvider.getIfAvailable();
        RunCoordinatorProperties props = coordinatorPropertiesProvider.getIfAvailable();
        Duration delay = props == null ? Duration.ZERO : props.runtimeCleanupDelay();
        for (UUID runId : overdue) {
            TerminalSettlement settlement = terminalService.expireDeadline(runId);
            if (settlement.isSettled()) {
                expired++;
                if (claims != null) {
                    claims.reserveRuntimeCleanup(runId, delay);
                }
            }
        }
        int cancelingChecked = 0;
        var canceling = jdbc.queryForList("""
                SELECT run_id FROM ai_runs
                WHERE status = 'CANCELING'
                ORDER BY cancel_requested_at, run_id
                LIMIT ?
                """, UUID.class, bounded);
        for (UUID runId : canceling) {
            cancelFinalizer.checkRun(runId);
            cancelingChecked++;
        }
        int closedOrphans = jdbc.update("""
                UPDATE run_dispatch_reservations
                SET state = 'CLOSED', updated_at = clock_timestamp()
                WHERE state = 'OPEN' AND commit_expires_at <= clock_timestamp()
                """);
        int cleanedUp = runtimeCleanupService == null ? 0 : runtimeCleanupService.drainDueCleanups(bounded);
        log.info("internal repair completed: expired={}, cancelingChecked={}, closedOrphans={}, runtimeCleanups={}",
                expired, cancelingChecked, closedOrphans, cleanedUp);
        return new RepairSummary(expired, cancelingChecked, closedOrphans, cleanedUp);
    }

    private Optional<RunSnapshotRow> readRun(UUID runId) {
        return jdbc.query("""
                SELECT status, attempt,
                       request_deadline_at <= clock_timestamp(),
                       lease_expires_at IS NULL OR lease_expires_at <= clock_timestamp(),
                       runtime_cleanup_at IS NOT NULL
                FROM ai_runs
                WHERE run_id = ?
                """, (rs, rowNum) -> new RunSnapshotRow(
                AiRunStatus.valueOf(rs.getString(1)),
                rs.getInt(2),
                rs.getBoolean(3),
                rs.getBoolean(4),
                rs.getBoolean(5)), runId).stream().findFirst();
    }
}
