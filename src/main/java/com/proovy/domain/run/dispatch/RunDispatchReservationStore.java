package com.proovy.domain.run.dispatch;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code run_dispatch_reservations} DB 저장소(V12).
 * 사전 커밋 wake 예약의 생성·세대 증가·원자적 커밋 펜스·worker 만료 닫기를 DB 행 잠금({@code FOR UPDATE}),
 * 사용자별 advisory 잠금, 유한 {@code lock_timeout}, 그리고 잠금 획득 뒤의 실제 DB wall clock({@code clock_timestamp()})으로 직렬화한다.
 */
@Component
public class RunDispatchReservationStore {

    /** 잠금 대기 상한: 장기 DB 락 대기로 commit window·HTTP 요청이 무한 대기하지 않게 한다. */
    public static final Duration DEFAULT_LOCK_TIMEOUT = Duration.ofSeconds(3);

    public enum State {
        OPEN,
        COMMITTED,
        CLOSED
    }

    public record Reservation(
            UUID reservationId,
            RunWakeOperation operation,
            String bindingKey,
            long userId,
            UUID runId,
            String requestFingerprint,
            int generation,
            State state,
            String taskName,
            Instant wakeProvenAt,
            Instant commitExpiresAt) {
    }

    /** admission 또는 cancel 트랜잭션 안에서 잠금·검증할 예약 펜스. */
    public record ReservationFence(
            UUID reservationId,
            RunWakeOperation operation,
            UUID runId,
            int generation) {
    }

    public enum WorkerInspectionOutcome {
        /** 예약이 COMMITTED이고 세대가 일치한다 — run 실행/취소 처리를 진행해야 한다. */
        COMMITTED,
        /** 예약이 아직 OPEN이고 commit window 안이다 — admission 커밋이 진행 중일 수 있으므로 503 재시도한다. */
        STILL_OPEN_RETRY,
        /** 예약이 없거나, 세대가 낡았거나, 만료돼 방금 CLOSED 처리됐다 — Brain 호출 없이 200 ACK. */
        CLOSED_OR_STALE_ACK
    }

    public record WorkerInspection(WorkerInspectionOutcome outcome, UUID runId, RunWakeOperation operation) {
    }

    public enum AcquireStatus {
        OPEN_READY,
        ALREADY_COMMITTED,
        CONFLICT_FINGERPRINT_OR_USER,
        QUOTA_EXCEEDED,
        GENERATION_EXHAUSTED
    }

    public record AcquireResult(AcquireStatus status, Reservation reservation) {
    }

    public enum AdvanceStatus {
        ADVANCED,
        ALREADY_COMMITTED,
        QUOTA_EXCEEDED,
        EXHAUSTED_OR_STALE
    }

    public record AdvanceResult(AdvanceStatus status, Reservation reservation) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    /**
     * OPEN 예약 생성·세대 전진·닫기·워커 검사는 항상 REQUIRES_NEW로 즉시 커밋한다.
     * 외부 @Transactional(예: 향후 S13 soft-delete 진입점) 안에서 호출되더라도 큐 생성 전에
     * 다른 DB 세션(워커)이 OPEN 예약을 반드시 관찰할 수 있게 보장한다.
     */
    private final TransactionTemplate requiresNewTx;

    public RunDispatchReservationStore(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
        if (tx != null && tx.getTransactionManager() != null) {
            TransactionTemplate rn = new TransactionTemplate(tx.getTransactionManager());
            rn.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewTx = rn;
        } else {
            this.requiresNewTx = tx;
        }
    }

    /**
     * 결정적 Cloud Tasks 태스크 이름을 만든다. 닫힌 세대의 이름은 절대 재사용하지 않는다.
     */
    public static String taskName(String queuePath, RunWakeOperation operation, UUID reservationId, int generation) {
        String base = queuePath.startsWith("/") ? queuePath.substring(1) : queuePath;
        return base + "/tasks/proovy-" + operation.wireValue().toLowerCase().replace('_', '-')
                + "-" + reservationId + "-g" + generation;
    }

    /** PostgreSQL {@code lock_timeout}(SQLSTATE 55P03)인지 원인 사슬에서 판정한다. */
    public static boolean isLockTimeout(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    /** 현재 트랜잭션의 DB 행 잠금 대기 상한({@code SET LOCAL lock_timeout})을 설정한다. */
    public void applyLocalLockTimeout(Duration timeout) {
        long ms = Math.max(50L, timeout == null ? DEFAULT_LOCK_TIMEOUT.toMillis() : timeout.toMillis());
        jdbc.execute("SET LOCAL lock_timeout = '" + ms + "ms'");
    }

    /** 잠금 대기 시간의 영향을 받지 않는 실제 DB wall clock({@code clock_timestamp()})을 읽는다. */
    public Instant currentDbWallClock() {
        OffsetDateTime ts = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
        return Objects.requireNonNull(ts, "clock_timestamp() returned null").toInstant().truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * {@code (operation, bindingKey)}에 대해 OPEN 예약을 확보하거나 기존 유효 예약을 재사용한다.
     * 사용자별 트랜잭션 advisory 잠금으로 병렬 요청의 오픈 예약 쿼터 우회를 차단하고,
     * 잠금 획득 후 실제 DB wall clock({@code clock_timestamp()}) 기준으로 만료 여부를 판정한다.
     */
    public AcquireResult acquireOrReuse(
            RunWakeOperation operation,
            String bindingKey,
            long userId,
            UUID candidateRunId,
            String requestFingerprint,
            String queuePath,
            Duration commitWindow,
            int maxGenerations,
            int maxOpenPerUser) {
        return requiresNewTx.execute(status -> {
            applyLocalLockTimeout(DEFAULT_LOCK_TIMEOUT);
            lockUserQuota(userId);
            Optional<Reservation> existing = lockByBinding(operation, bindingKey);
            if (existing.isPresent()) {
                Reservation row = existing.get();
                if (row.userId() != userId
                        || !Objects.equals(row.requestFingerprint(), requestFingerprint)) {
                    return new AcquireResult(AcquireStatus.CONFLICT_FINGERPRINT_OR_USER, row);
                }
                if (row.state() == State.COMMITTED) {
                    return new AcquireResult(AcquireStatus.ALREADY_COMMITTED, row);
                }
                if (row.state() == State.OPEN && isOpenNotExpired(row.reservationId())) {
                    return new AcquireResult(AcquireStatus.OPEN_READY, row);
                }
                int nextGen = row.generation() + 1;
                if (nextGen > maxGenerations) {
                    // 이전 commit window가 완전히 만료된 CLOSED 미커밋 행은 새 reservationId·새 taskName으로 복구할 수 있다
                    // (구 reservationId의 모든 태스크 이름은 테이블에서 제거되므로 영구 불활성·재사용 금지 유지).
                    if (row.state() == State.CLOSED && row.wakeProvenAt() == null
                            && isCommitWindowExpired(row.reservationId())) {
                        if (countOpenForUser(userId) >= maxOpenPerUser) {
                            return new AcquireResult(AcquireStatus.QUOTA_EXCEEDED, row);
                        }
                        UUID freshReservationId = UUID.randomUUID();
                        UUID freshRunId = candidateRunId != null ? candidateRunId : row.runId();
                        String freshTask = taskName(queuePath, operation, freshReservationId, 1);
                        jdbc.update("""
                                UPDATE run_dispatch_reservations
                                SET reservation_id = ?, run_id = ?, generation = 1, state = 'OPEN',
                                    task_name = ?, wake_proven_at = NULL,
                                    commit_expires_at = clock_timestamp() + make_interval(secs => ?),
                                    updated_at = clock_timestamp()
                                WHERE reservation_id = ? AND state = 'CLOSED'
                                """, freshReservationId, freshRunId, freshTask, seconds(commitWindow),
                                row.reservationId());
                        return new AcquireResult(AcquireStatus.OPEN_READY,
                                lockById(freshReservationId).orElseThrow());
                    }
                    return new AcquireResult(AcquireStatus.GENERATION_EXHAUSTED, row);
                }
                if (countOpenForUser(userId) >= maxOpenPerUser) {
                    return new AcquireResult(AcquireStatus.QUOTA_EXCEEDED, row);
                }
                String nextTask = taskName(queuePath, operation, row.reservationId(), nextGen);
                jdbc.update("""
                        UPDATE run_dispatch_reservations
                        SET generation = ?, state = 'OPEN', task_name = ?, wake_proven_at = NULL,
                            commit_expires_at = clock_timestamp() + make_interval(secs => ?),
                            updated_at = clock_timestamp()
                        WHERE reservation_id = ?
                        """, nextGen, nextTask, seconds(commitWindow), row.reservationId());
                return new AcquireResult(AcquireStatus.OPEN_READY, lockById(row.reservationId()).orElseThrow());
            }

            if (countOpenForUser(userId) >= maxOpenPerUser) {
                return new AcquireResult(AcquireStatus.QUOTA_EXCEEDED, null);
            }
            UUID reservationId = UUID.randomUUID();
            UUID runId = candidateRunId != null ? candidateRunId : UUID.randomUUID();
            String initialTask = taskName(queuePath, operation, reservationId, 1);
            jdbc.update("""
                    INSERT INTO run_dispatch_reservations
                        (reservation_id, operation, binding_key, user_id, run_id, request_fingerprint,
                         generation, state, task_name, commit_expires_at, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 1, 'OPEN', ?,
                            clock_timestamp() + make_interval(secs => ?), clock_timestamp(), clock_timestamp())
                    """, reservationId, operation.name(), bindingKey, userId, runId, requestFingerprint,
                    initialTask, seconds(commitWindow));
            return new AcquireResult(AcquireStatus.OPEN_READY, lockById(reservationId).orElseThrow());
        });
    }

    /**
     * tombstone(404) 또는 미생성 확인 시 사용자별 쿼터 잠금 아래 현재 세대를 닫고 새 세대·새 태스크 이름을 발급한다.
     * 재오픈(CLOSED 또는 만료 OPEN → OPEN) 시에도 사용자 오픈 쿼터를 반드시 재검사한다.
     */
    public AdvanceResult advanceGeneration(
            UUID reservationId, int expectedGeneration, String queuePath, Duration commitWindow,
            int maxGenerations, int maxOpenPerUser) {
        return requiresNewTx.execute(status -> {
            applyLocalLockTimeout(DEFAULT_LOCK_TIMEOUT);
            List<Long> ownerRows = jdbc.queryForList(
                    "SELECT user_id FROM run_dispatch_reservations WHERE reservation_id = ?",
                    Long.class, reservationId);
            if (ownerRows.isEmpty()) {
                return new AdvanceResult(AdvanceStatus.EXHAUSTED_OR_STALE, null);
            }
            long userId = ownerRows.get(0);
            // acquireOrReuse와 동일한 잠금 순서: 사용자 advisory 잠금 → 예약 행 FOR UPDATE
            lockUserQuota(userId);
            Optional<Reservation> locked = lockById(reservationId);
            if (locked.isEmpty()) {
                return new AdvanceResult(AdvanceStatus.EXHAUSTED_OR_STALE, null);
            }
            Reservation row = locked.get();
            if (row.state() == State.COMMITTED) {
                return new AdvanceResult(AdvanceStatus.ALREADY_COMMITTED, row);
            }
            if (row.generation() != expectedGeneration) {
                return new AdvanceResult(AdvanceStatus.EXHAUSTED_OR_STALE, row);
            }
            int nextGen = row.generation() + 1;
            if (nextGen > maxGenerations) {
                jdbc.update("""
                        UPDATE run_dispatch_reservations
                        SET state = 'CLOSED', updated_at = clock_timestamp()
                        WHERE reservation_id = ? AND state = 'OPEN' AND generation = ?
                        """, reservationId, expectedGeneration);
                return new AdvanceResult(AdvanceStatus.EXHAUSTED_OR_STALE, row);
            }
            boolean alreadyCountedOpen = row.state() == State.OPEN && isOpenNotExpired(reservationId);
            if (!alreadyCountedOpen && countOpenForUser(row.userId()) >= maxOpenPerUser) {
                jdbc.update("""
                        UPDATE run_dispatch_reservations
                        SET state = 'CLOSED', updated_at = clock_timestamp()
                        WHERE reservation_id = ? AND state = 'OPEN' AND generation = ?
                        """, reservationId, expectedGeneration);
                return new AdvanceResult(AdvanceStatus.QUOTA_EXCEEDED, row);
            }
            String nextTask = taskName(queuePath, row.operation(), reservationId, nextGen);
            jdbc.update("""
                    UPDATE run_dispatch_reservations
                    SET generation = ?, state = 'OPEN', task_name = ?, wake_proven_at = NULL,
                        commit_expires_at = clock_timestamp() + make_interval(secs => ?),
                        updated_at = clock_timestamp()
                    WHERE reservation_id = ? AND generation = ? AND state IN ('OPEN', 'CLOSED')
                    """, nextGen, nextTask, seconds(commitWindow), reservationId, expectedGeneration);
            return new AdvanceResult(AdvanceStatus.ADVANCED, lockById(reservationId).orElseThrow());
        });
    }

    /**
     * 큐 장애·전제조건 실패로 커밋을 포기할 때 아직 OPEN인 해당 세대를 닫는다.
     */
    public void closeIfOpen(UUID reservationId, int expectedGeneration) {
        requiresNewTx.executeWithoutResult(status -> {
            applyLocalLockTimeout(DEFAULT_LOCK_TIMEOUT);
            jdbc.update("""
                    UPDATE run_dispatch_reservations
                    SET state = 'CLOSED', updated_at = clock_timestamp()
                    WHERE reservation_id = ? AND generation = ? AND state = 'OPEN'
                    """, reservationId, expectedGeneration);
        });
    }

    /**
     * 호출자의 admission 또는 cancel DB 트랜잭션 <b>안에서</b> 예약 행을 {@code FOR UPDATE}로 잠그고,
     * 잠금을 얻은 직후의 실제 DB wall clock({@code clock_timestamp()})으로 {@code OPEN}·동일 세대·미만료를 검증한 뒤
     * {@code COMMITTED}로 확정한다. 성공 시 확정 시점의 DB wall clock을 돌려준다.
     */
    public Optional<Instant> commitInCurrentTransactionReturningDbClock(ReservationFence fence) {
        Optional<Reservation> locked = lockById(fence.reservationId());
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        List<OffsetDateTime> committedAt = jdbc.queryForList("""
                UPDATE run_dispatch_reservations
                SET state = 'COMMITTED', wake_proven_at = clock_timestamp(), updated_at = clock_timestamp()
                WHERE reservation_id = ? AND operation = ? AND run_id = ? AND generation = ?
                  AND state = 'OPEN' AND commit_expires_at > clock_timestamp()
                RETURNING wake_proven_at
                """, OffsetDateTime.class,
                fence.reservationId(), fence.operation().name(), fence.runId(), fence.generation());
        if (committedAt.size() != 1 || committedAt.get(0) == null) {
            return Optional.empty();
        }
        return Optional.of(committedAt.get(0).toInstant().truncatedTo(ChronoUnit.MICROS));
    }

    public boolean commitInCurrentTransaction(ReservationFence fence) {
        return commitInCurrentTransactionReturningDbClock(fence).isPresent();
    }

    /**
     * worker 진입 시 DB 예약 행을 {@code FOR UPDATE}로 직렬화 검사한다.
     * 잠금 획득 후 실제 DB wall clock({@code clock_timestamp()})으로 만료 여부를 판정한다.
     */
    public WorkerInspection inspectForWorker(RunWakePayload payload) {
        return requiresNewTx.execute(status -> {
            applyLocalLockTimeout(DEFAULT_LOCK_TIMEOUT);
            Optional<Reservation> locked = lockById(payload.reservationId());
            if (locked.isEmpty()) {
                return new WorkerInspection(WorkerInspectionOutcome.CLOSED_OR_STALE_ACK, null, payload.operation());
            }
            Reservation row = locked.get();
            if (row.operation() != payload.operation() || row.generation() != payload.generation()) {
                return new WorkerInspection(WorkerInspectionOutcome.CLOSED_OR_STALE_ACK, row.runId(), row.operation());
            }
            if (row.state() == State.COMMITTED) {
                return new WorkerInspection(WorkerInspectionOutcome.COMMITTED, row.runId(), row.operation());
            }
            if (row.state() == State.CLOSED) {
                return new WorkerInspection(WorkerInspectionOutcome.CLOSED_OR_STALE_ACK, row.runId(), row.operation());
            }
            // state == OPEN: 잠금 획득 이후 실제 DB wall clock으로 만료 여부를 확인한다.
            if (isOpenNotExpired(row.reservationId())) {
                return new WorkerInspection(WorkerInspectionOutcome.STILL_OPEN_RETRY, row.runId(), row.operation());
            }
            // commit window 만료: 이제 어떠한 지연 admission 트랜잭션도 이 세대로 커밋할 수 없다.
            jdbc.update("""
                    UPDATE run_dispatch_reservations
                    SET state = 'CLOSED', updated_at = clock_timestamp()
                    WHERE reservation_id = ? AND generation = ? AND state = 'OPEN'
                    """, row.reservationId(), row.generation());
            return new WorkerInspection(WorkerInspectionOutcome.CLOSED_OR_STALE_ACK, row.runId(), row.operation());
        });
    }

    public Optional<Reservation> findById(UUID reservationId) {
        return jdbc.query(SELECT_BY_ID, this::mapRow, reservationId).stream().findFirst();
    }

    public boolean hasCommittedWake(UUID runId, RunWakeOperation operation) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM run_dispatch_reservations
                    WHERE run_id = ? AND operation = ? AND state = 'COMMITTED'
                )
                """, Boolean.class, runId, operation.name());
        return Boolean.TRUE.equals(exists);
    }

    private void lockUserQuota(long userId) {
        jdbc.query(
                "SELECT pg_advisory_xact_lock(hashtextextended('proovy:rdr:user:' || CAST(? AS text), 0))",
                rs -> null, userId);
    }

    private Optional<Reservation> lockByBinding(RunWakeOperation operation, String bindingKey) {
        return jdbc.query("""
                SELECT reservation_id, operation, binding_key, user_id, run_id, request_fingerprint,
                       generation, state, task_name, wake_proven_at, commit_expires_at
                FROM run_dispatch_reservations
                WHERE operation = ? AND binding_key = ?
                FOR UPDATE
                """, this::mapRow, operation.name(), bindingKey).stream().findFirst();
    }

    private Optional<Reservation> lockById(UUID reservationId) {
        return jdbc.query(SELECT_BY_ID + " FOR UPDATE", this::mapRow, reservationId).stream().findFirst();
    }

    private boolean isOpenNotExpired(UUID reservationId) {
        Boolean live = jdbc.queryForObject("""
                SELECT state = 'OPEN' AND commit_expires_at > clock_timestamp()
                FROM run_dispatch_reservations WHERE reservation_id = ?
                """, Boolean.class, reservationId);
        return Boolean.TRUE.equals(live);
    }

    private boolean isCommitWindowExpired(UUID reservationId) {
        Boolean expired = jdbc.queryForObject("""
                SELECT commit_expires_at <= clock_timestamp()
                FROM run_dispatch_reservations WHERE reservation_id = ?
                """, Boolean.class, reservationId);
        return Boolean.TRUE.equals(expired);
    }

    private int countOpenForUser(long userId) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM run_dispatch_reservations
                WHERE user_id = ? AND state = 'OPEN' AND commit_expires_at > clock_timestamp()
                """, Integer.class, userId);
        return count == null ? 0 : count;
    }

    private static final String SELECT_BY_ID = """
            SELECT reservation_id, operation, binding_key, user_id, run_id, request_fingerprint,
                   generation, state, task_name, wake_proven_at, commit_expires_at
            FROM run_dispatch_reservations
            WHERE reservation_id = ?
            """;

    private Reservation mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Reservation(
                rs.getObject(1, UUID.class),
                RunWakeOperation.valueOf(rs.getString(2)),
                rs.getString(3),
                rs.getLong(4),
                rs.getObject(5, UUID.class),
                rs.getString(6),
                rs.getInt(7),
                State.valueOf(rs.getString(8)),
                rs.getString(9),
                instant(rs, 10),
                instant(rs, 11));
    }

    private static Instant instant(java.sql.ResultSet rs, int col) throws java.sql.SQLException {
        OffsetDateTime odt = rs.getObject(col, OffsetDateTime.class);
        return odt == null ? null : odt.toInstant();
    }

    private static double seconds(Duration duration) {
        return duration.toNanos() / 1_000_000_000.0;
    }
}
