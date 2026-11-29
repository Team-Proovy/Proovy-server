package com.proovy.domain.run.coordinator;

import com.proovy.domain.run.dispatch.RunDispatchReservationStore;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * coordinator의 DB 경계. 모든 메서드는 짧은 자기 transaction(또는 단일 문장)이고 Brain 호출 중에 열려 있지 않다.
 * 시각은 DB {@code now()}를 쓴다(여러 Server 인스턴스가 같은 시계로 lease를 비교한다).
 * <ul>
 *   <li>coordinator lease({@code run_coordinator_leases}, V4): 보유자 하나만 claim한다.</li>
 *   <li>claim: {@code PENDING → RUNNING}, attempt 0 → 1, 새 fence·run lease. attempt를 올리는 유일한 경로다.</li>
 *   <li>run lease·heartbeat·RETRYING 표시·종료 시 lease 만료·runtime cleanup 예약.</li>
 *   <li>stale 회수(1.85): lease가 만료된 {@code RUNNING|RETRYING} run의 lease만 같은 attempt·fence로 인수한다.
 *       attempt·fence를 바꾸지 않고 {@code recovery_count}(V5)만 1 올린다.</li>
 * </ul>
 * 잠금은 {@code ai_runs} 행 하나(claim은 {@code SKIP LOCKED})뿐이라 Note → run 순서의 terminal·취소 transaction과
 * 교착하지 않는다.
 */
public class RunClaimStore {

    static final String COORDINATOR = "run";

    /** 전역 claim 잠금·행 잠금 대기 상한: 단일 run 행 대기가 전체 claim 경로를 막지 못하게 짧게 제한한다. */
    static final Duration CLAIM_LOCK_TIMEOUT = Duration.ofMillis(500);

    /** 모든 claim 레인(local-poll·cloud-tasks)이 전역 슬롯 수 계산과 신규 PENDING→RUNNING claim을 한 트랜잭션으로 직렬화하는 공유 DB 잠금. */
    private static final String LOCK_GLOBAL_CLAIM_SLOT =
            "SELECT pg_advisory_xact_lock(hashtextextended('proovy:run:global-claim-slot', 0))";

    public enum ClaimByIdOutcome {
        CLAIMED,
        SATURATED,
        NOT_CLAIMABLE,
        LOCK_CONTENDED,
        STOPPING
    }

    public record ClaimByIdResult(ClaimByIdOutcome outcome, ClaimedRun claim) {
    }

    private static final String ACQUIRE_LEASE = """
            INSERT INTO run_coordinator_leases AS l (coordinator, owner, epoch, acquired_at, renewed_at, expires_at)
            VALUES (?, ?, 1, clock_timestamp(), clock_timestamp(), clock_timestamp() + make_interval(secs => ?))
            ON CONFLICT (coordinator) DO UPDATE SET
                owner = EXCLUDED.owner,
                epoch = l.epoch + CASE WHEN l.owner = EXCLUDED.owner THEN 0 ELSE 1 END,
                acquired_at = CASE WHEN l.owner = EXCLUDED.owner THEN l.acquired_at ELSE clock_timestamp() END,
                renewed_at = clock_timestamp(),
                expires_at = EXCLUDED.expires_at
            WHERE l.owner = EXCLUDED.owner OR l.expires_at <= clock_timestamp()
            RETURNING epoch
            """;
    private static final String HOLD_LEASE = """
            SELECT 1 FROM run_coordinator_leases
            WHERE coordinator = ? AND owner = ? AND expires_at > clock_timestamp() FOR SHARE
            """;
    private static final String CLAIM = """
            WITH picked AS (
                SELECT run_id FROM ai_runs
                WHERE status = 'PENDING' AND request_deadline_at > clock_timestamp() + make_interval(secs => ?)
                ORDER BY created_at, run_id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
            )
            UPDATE ai_runs r
            SET status = 'RUNNING', attempt = 1, fence_token = ?, started_at = clock_timestamp(), lease_owner = ?,
                lease_expires_at = clock_timestamp() + make_interval(secs => ?), heartbeat_at = clock_timestamp()
            FROM picked
            WHERE r.run_id = picked.run_id AND r.status = 'PENDING' AND r.attempt = 0
            RETURNING r.run_id
            """;
    private static final String TAKE_OVER = """
            WITH picked AS (
                SELECT run_id FROM ai_runs
                WHERE run_id = ? AND status IN ('RUNNING', 'RETRYING') AND attempt >= 1
                  AND lease_expires_at <= clock_timestamp() AND request_deadline_at > clock_timestamp()
                FOR UPDATE SKIP LOCKED
            )
            UPDATE ai_runs r
            SET lease_owner = ?, lease_expires_at = clock_timestamp() + make_interval(secs => ?),
                heartbeat_at = clock_timestamp(), recovery_count = recovery_count + 1
            FROM picked
            WHERE r.run_id = picked.run_id
            RETURNING r.attempt, r.fence_token, r.recovery_count
            """;
    private static final String OWNED = """
            run_id = ? AND attempt = ? AND fence_token = ? AND lease_owner = ?
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public RunClaimStore(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /** coordinator lease를 얻거나 갱신한다. 다른 살아 있는 보유자가 있으면 false(이 인스턴스는 claim하지 않는다). */
    public boolean acquireCoordinatorLease(String owner, Duration ttl) {
        List<Long> epoch = jdbc.queryForList(ACQUIRE_LEASE, Long.class, COORDINATOR, owner, seconds(ttl));
        return !epoch.isEmpty();
    }

    /** 종료 시 자기 coordinator lease를 즉시 만료시킨다(다음 인스턴스가 TTL을 기다리지 않게). */
    public void releaseCoordinatorLease(String owner) {
        jdbc.update("""
                UPDATE run_coordinator_leases SET expires_at = renewed_at + interval '1 microsecond'
                WHERE coordinator = ? AND owner = ?
                """, COORDINATOR, owner);
    }

    /** 종료 예산 안에서 statement/lock timeout을 적용해 coordinator lease를 즉시 만료시킨다. */
    public void releaseCoordinatorLeaseBounded(String owner, Duration timeout) {
        releaseCoordinatorLeaseBounded(owner, timeout, () -> false);
    }

    /** 종료 예산과 중단 조건(연결 획득 후·커밋 직전 재검사)을 적용해 coordinator lease를 즉시 만료시킨다. */
    public void releaseCoordinatorLeaseBounded(String owner, Duration timeout, BooleanSupplier shouldAbort) {
        if (aborted(shouldAbort) || isExhausted(timeout)) {
            return;
        }
        tx.executeWithoutResult(status -> {
            if (aborted(shouldAbort)) {
                status.setRollbackOnly();
                return;
            }
            applyBoundedTimeouts(timeout);
            releaseCoordinatorLease(owner);
            if (aborted(shouldAbort)) {
                status.setRollbackOnly();
            }
        });
    }

    /**
     * 전역 슬롯을 차지하는 실행 수(모든 Server 인스턴스): Brain에 위임됐을 수 있는 비terminal run
     * ({@code attempt >= 1 AND status IN (RUNNING, RETRYING, CANCELING)}). lease 상태와 무관하다 — 종료·crash·OBSOLETE로
     * heartbeat가 끊긴 run도 Brain에서 아직 실행 중일 수 있으므로, terminal(deadline sweep·회수·취소 확정)이 될 때까지 센다.
     * Brain 인스턴스 상한을 전역 슬롯의 대체물로 쓰지 않기 위해서다(spec 07, docs/plan/09).
     */
    public int countActiveExecutions() {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM ai_runs
                WHERE status IN ('RUNNING', 'RETRYING', 'CANCELING') AND attempt >= 1
                """, Integer.class);
        return count == null ? 0 : count;
    }

    /**
     * coordinator lease를 쥔 채로 가장 오래된 PENDING run 하나를 claim한다. 다른 transaction이 잡은 run(취소 중 등)은
     * 건너뛴다. lease가 없으면(다른 인스턴스로 넘어감) 아무것도 claim하지 않는다.
     */
    public Optional<ClaimedRun> claimNext(String owner, String fenceToken, Duration leaseTtl,
            Duration minRemaining) {
        return claimNext(owner, fenceToken, leaseTtl, minRemaining, Integer.MAX_VALUE);
    }

    /**
     * 공유 DB advisory 잠금({@code LOCK_GLOBAL_CLAIM_SLOT}) 아래 활성 실행 수 검사와 PENDING→RUNNING claim을
     * 단일 트랜잭션으로 직렬화한다. 짧은 {@code lock_timeout}과 {@code SKIP LOCKED}·잠금 후 {@code clock_timestamp()}를 쓴다.
     */
    public Optional<ClaimedRun> claimNext(String owner, String fenceToken, Duration leaseTtl,
            Duration minRemaining, int maxConcurrentRuns) {
        return claimNext(owner, fenceToken, leaseTtl, minRemaining, maxConcurrentRuns, () -> false, CLAIM_LOCK_TIMEOUT);
    }

    /** 종료 중단 조건(연결 획득 후·잠금 획득 후·커밋 직전 재검사 + rollback)과 DB timeout을 함께 적용하는 claimNext. */
    public Optional<ClaimedRun> claimNext(String owner, String fenceToken, Duration leaseTtl,
            Duration minRemaining, int maxConcurrentRuns, BooleanSupplier shouldAbort, Duration timeout) {
        if (aborted(shouldAbort) || isExhausted(timeout)) {
            return Optional.empty();
        }
        try {
            return tx.execute(status -> {
                if (aborted(shouldAbort)) {
                    status.setRollbackOnly();
                    return Optional.<ClaimedRun>empty();
                }
                applyBoundedTimeouts(timeout);
                if (jdbc.queryForList(HOLD_LEASE, Integer.class, COORDINATOR, owner).isEmpty()) {
                    return Optional.<ClaimedRun>empty();
                }
                lockGlobalClaimSlot();
                if (aborted(shouldAbort)) {
                    status.setRollbackOnly();
                    return Optional.<ClaimedRun>empty();
                }
                if (countActiveExecutions() >= maxConcurrentRuns) {
                    return Optional.<ClaimedRun>empty();
                }
                List<UUID> claimed = jdbc.queryForList(CLAIM, UUID.class, seconds(minRemaining), fenceToken, owner,
                        seconds(leaseTtl));
                if (aborted(shouldAbort)) {
                    status.setRollbackOnly();
                    return Optional.<ClaimedRun>empty();
                }
                return claimed.stream().findFirst().map(runId -> new ClaimedRun(runId, 1, fenceToken));
            });
        } catch (RuntimeException e) {
            if (aborted(shouldAbort) || RunDispatchReservationStore.isLockTimeout(e)) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * cloud-tasks 워커용 단건 조건부 claim: 공유 DB 잠금 아래 전역 활성 슬롯 상한({@code maxConcurrentRuns})과
     * {@code PENDING ∧ attempt=0} 조건을 한 트랜잭션으로 원자적 검증·인수한다.
     * 대상 행은 {@code FOR UPDATE SKIP LOCKED}로 잡아, 다른 트랜잭션이 한 run 행을 잠그고 있더라도
     * 전역 잠금을 쥔 채 대기하거나 다른 Note의 claim을 연쇄 차단하지 않는다.
     */
    public ClaimByIdResult claimById(UUID runId, String owner, String fenceToken, Duration leaseTtl,
            Duration minRemaining, int maxConcurrentRuns) {
        return claimById(runId, owner, fenceToken, leaseTtl, minRemaining, maxConcurrentRuns,
                () -> false, CLAIM_LOCK_TIMEOUT);
    }

    /** 종료 중단 조건(연결 획득 후·잠금 획득 후·커밋 직전 재검사 + rollback)과 DB timeout을 함께 적용하는 단건 claimById. */
    public ClaimByIdResult claimById(UUID runId, String owner, String fenceToken, Duration leaseTtl,
            Duration minRemaining, int maxConcurrentRuns, BooleanSupplier shouldAbort, Duration timeout) {
        if (aborted(shouldAbort) || isExhausted(timeout)) {
            return new ClaimByIdResult(ClaimByIdOutcome.STOPPING, null);
        }
        try {
            return tx.execute(status -> {
                if (aborted(shouldAbort)) {
                    status.setRollbackOnly();
                    return new ClaimByIdResult(ClaimByIdOutcome.STOPPING, null);
                }
                applyBoundedTimeouts(timeout);
                lockGlobalClaimSlot();
                if (aborted(shouldAbort)) {
                    status.setRollbackOnly();
                    return new ClaimByIdResult(ClaimByIdOutcome.STOPPING, null);
                }
                if (countActiveExecutions() >= maxConcurrentRuns) {
                    return new ClaimByIdResult(ClaimByIdOutcome.SATURATED, null);
                }
                List<UUID> claimed = jdbc.queryForList("""
                        WITH picked AS (
                            SELECT run_id FROM ai_runs
                            WHERE run_id = ? AND status = 'PENDING' AND attempt = 0
                              AND request_deadline_at > clock_timestamp() + make_interval(secs => ?)
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE ai_runs r
                        SET status = 'RUNNING', attempt = 1, fence_token = ?, started_at = clock_timestamp(),
                            lease_owner = ?, lease_expires_at = clock_timestamp() + make_interval(secs => ?),
                            heartbeat_at = clock_timestamp()
                        FROM picked
                        WHERE r.run_id = picked.run_id AND r.status = 'PENDING' AND r.attempt = 0
                        RETURNING r.run_id
                        """, UUID.class, runId, seconds(minRemaining), fenceToken, owner, seconds(leaseTtl));
                if (aborted(shouldAbort)) {
                    status.setRollbackOnly();
                    return new ClaimByIdResult(ClaimByIdOutcome.STOPPING, null);
                }
                return claimed.stream().findFirst()
                        .map(id -> new ClaimByIdResult(ClaimByIdOutcome.CLAIMED, new ClaimedRun(id, 1, fenceToken)))
                        .orElseGet(() -> new ClaimByIdResult(ClaimByIdOutcome.NOT_CLAIMABLE, null));
            });
        } catch (RuntimeException e) {
            if (aborted(shouldAbort)) {
                return new ClaimByIdResult(ClaimByIdOutcome.STOPPING, null);
            }
            if (RunDispatchReservationStore.isLockTimeout(e)) {
                return new ClaimByIdResult(ClaimByIdOutcome.LOCK_CONTENDED, null);
            }
            throw e;
        }
    }

    public Optional<ClaimedRun> claimById(UUID runId, String owner, String fenceToken, Duration leaseTtl,
            Duration minRemaining) {
        ClaimByIdResult result = claimById(runId, owner, fenceToken, leaseTtl, minRemaining, Integer.MAX_VALUE);
        return Optional.ofNullable(result.claim());
    }

    private void lockGlobalClaimSlot() {
        jdbc.query(LOCK_GLOBAL_CLAIM_SLOT, rs -> null);
    }

    private void applyBoundedTimeouts(Duration timeout) {
        long ms = Math.max(50L, timeout == null ? CLAIM_LOCK_TIMEOUT.toMillis() : timeout.toMillis());
        jdbc.execute("SET LOCAL lock_timeout = '" + ms + "ms'");
        jdbc.execute("SET LOCAL statement_timeout = '" + ms + "ms'");
    }

    private static boolean aborted(BooleanSupplier shouldAbort) {
        return Thread.currentThread().isInterrupted() || (shouldAbort != null && shouldAbort.getAsBoolean());
    }

    private static boolean isExhausted(Duration timeout) {
        return timeout != null && (timeout.isZero() || timeout.isNegative());
    }

    /**
     * cloud-tasks 워커용 단건 stale 인수: coordinator lease 없이 만료된 {@code RUNNING|RETRYING} run 하나만
     * 같은 attempt·fence로 인수하고 {@code recovery_count}를 1 올린다({@code SKIP LOCKED}로 연쇄 대기 차단).
     */
    public Optional<StaleRun> takeOverById(UUID runId, String owner, Duration leaseTtl) {
        return takeOverById(runId, owner, leaseTtl, () -> false, CLAIM_LOCK_TIMEOUT);
    }

    /** 종료 중단 조건(연결 획득 후·커밋 직전 재검사 + rollback)과 DB timeout을 적용하는 단건 stale 인수. */
    public Optional<StaleRun> takeOverById(UUID runId, String owner, Duration leaseTtl,
            BooleanSupplier shouldAbort, Duration timeout) {
        if (aborted(shouldAbort) || isExhausted(timeout)) {
            return Optional.empty();
        }
        try {
            return tx.execute(status -> {
                if (aborted(shouldAbort)) {
                    status.setRollbackOnly();
                    return Optional.<StaleRun>empty();
                }
                applyBoundedTimeouts(timeout);
                List<StaleRun> taken = jdbc.query(TAKE_OVER, (rs, i) -> new StaleRun(
                        new ClaimedRun(runId, rs.getInt("attempt"), rs.getString("fence_token")),
                        rs.getInt("recovery_count")), runId, owner, seconds(leaseTtl));
                if (aborted(shouldAbort)) {
                    status.setRollbackOnly();
                    return Optional.<StaleRun>empty();
                }
                return taken.stream().findFirst();
            });
        } catch (RuntimeException e) {
            if (aborted(shouldAbort) || RunDispatchReservationStore.isLockTimeout(e)) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * run lease·heartbeat 갱신(DB 실제 시계 기준 아직 살아 있는 lease만 갱신).
     * 이미 만료된 lease를 늦은 heartbeat가 되살리지 못하도록 {@code lease_expires_at > clock_timestamp()}을
     * 원자적으로 요구한다. false면 이 attempt·fence·owner의 활성 실행이 아니다.
     */
    public boolean heartbeat(ClaimedRun run, String owner, Duration leaseTtl) {
        // The materialized row is returned only after FOR UPDATE acquires the lock.
        return jdbc.update("""
                WITH locked AS MATERIALIZED (
                    SELECT run_id, lease_expires_at
                    FROM ai_runs
                    WHERE status IN ('RUNNING', 'RETRYING', 'CANCELING') AND
                """ + OWNED + """
                    FOR UPDATE
                ), observed AS MATERIALIZED (
                    SELECT run_id, lease_expires_at, clock_timestamp() AS renewed_at
                    FROM locked
                )
                UPDATE ai_runs r
                SET heartbeat_at = observed.renewed_at,
                    lease_expires_at = observed.renewed_at + make_interval(secs => ?)
                FROM observed
                WHERE r.run_id = observed.run_id AND observed.lease_expires_at > observed.renewed_at
                """, run.runId(), run.attempt(), run.fenceToken(), owner, seconds(leaseTtl)) == 1;
    }

    /** 같은 attempt 재전달 전: {@code RUNNING|RETRYING → RETRYING}, retry_count + 1. false면 이 실행이 아니다. */
    public boolean markRetrying(ClaimedRun run, String owner) {
        return jdbc.update("""
                UPDATE ai_runs SET status = 'RETRYING', retry_count = retry_count + 1
                WHERE status IN ('RUNNING', 'RETRYING') AND
                """ + OWNED, run.runId(), run.attempt(), run.fenceToken(), owner) == 1;
    }

    /** 재전달한 stream이 frame을 내기 시작했다: {@code RETRYING → RUNNING}. */
    public boolean markRunning(ClaimedRun run, String owner) {
        return jdbc.update("""
                UPDATE ai_runs SET status = 'RUNNING' WHERE status = 'RETRYING' AND
                """ + OWNED, run.runId(), run.attempt(), run.fenceToken(), owner) == 1;
    }

    /**
     * 종료(worker 정리)할 때 진행 중 run의 lease를 즉시 만료시킨다. run은 terminal이 아니라 그대로 RUNNING|RETRYING이고
     * stale 회수(1.85)의 대상이 된다. transport 종료를 성공으로 보지 않는다.
     */
    public boolean expireLease(ClaimedRun run, String owner) {
        return jdbc.update("""
                UPDATE ai_runs SET lease_expires_at = clock_timestamp()
                WHERE status IN ('RUNNING', 'RETRYING', 'CANCELING') AND
                """ + OWNED, run.runId(), run.attempt(), run.fenceToken(), owner) == 1;
    }

    /** 종료 예산 안에서 statement/lock timeout을 적용해 run lease를 즉시 만료시킨다. */
    public boolean expireLeaseBounded(ClaimedRun run, String owner, Duration timeout) {
        return expireLeaseBounded(run, owner, timeout, () -> false);
    }

    /** 종료 예산과 중단 조건(연결 획득 후·커밋 직전 재검사 + rollback)을 적용해 run lease를 즉시 만료시킨다. */
    public boolean expireLeaseBounded(ClaimedRun run, String owner, Duration timeout, BooleanSupplier shouldAbort) {
        if (aborted(shouldAbort) || isExhausted(timeout)) {
            return false;
        }
        Boolean updated = tx.execute(status -> {
            if (aborted(shouldAbort)) {
                status.setRollbackOnly();
                return false;
            }
            applyBoundedTimeouts(timeout);
            boolean ok = expireLease(run, owner);
            if (aborted(shouldAbort)) {
                status.setRollbackOnly();
                return false;
            }
            return ok;
        });
        return Boolean.TRUE.equals(updated);
    }

    /**
     * terminal run의 Brain runtime cleanup 예약(1.82 인계). Brain record가 있을 수 있는
     * run(attempt ≥ 1)에 {@code ai_runs.runtime_cleanup_at}과 cascade 독립 {@code run_runtime_cleanup_outbox}를
     * 같은 트랜잭션에서 멱등 기록한다.
     */
    public boolean reserveRuntimeCleanup(UUID runId, Duration delay) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            double delaySecs = seconds(delay);
            int updated = jdbc.update("""
                    UPDATE ai_runs SET runtime_cleanup_at = clock_timestamp() + make_interval(secs => ?)
                    WHERE run_id = ? AND status IN ('COMPLETED', 'FAILED', 'CANCELED') AND attempt >= 1
                      AND runtime_cleanup_at IS NULL
                    """, delaySecs, runId);
            int inserted = jdbc.update("""
                    INSERT INTO run_runtime_cleanup_outbox
                        (run_id, source_terminal, request_deadline_at, attempt, fence_token, available_at, created_at, updated_at)
                    SELECT run_id,
                           TRUE,
                           request_deadline_at,
                           attempt,
                           fence_token,
                           COALESCE(runtime_cleanup_at, clock_timestamp() + make_interval(secs => ?)),
                           clock_timestamp(),
                           clock_timestamp()
                    FROM ai_runs
                    WHERE run_id = ? AND status IN ('COMPLETED', 'FAILED', 'CANCELED') AND attempt >= 1
                    ON CONFLICT (run_id) DO NOTHING
                    """, delaySecs, runId);
            return updated == 1 || inserted == 1;
        }));
    }

    /** 요청 deadline이 지난 진행 중 run({@code idx_ai_runs_deadline}). CANCELING은 취소 경로(1.84)가 끝낸다. */
    public List<UUID> findDeadlinePassed(int limit) {
        return jdbc.queryForList("""
                SELECT run_id FROM ai_runs
                WHERE status IN ('PENDING', 'RUNNING', 'RETRYING') AND request_deadline_at <= now()
                ORDER BY request_deadline_at
                LIMIT ?
                """, UUID.class, limit);
    }

    /**
     * 회수 후보: lease가 만료된 {@code RUNNING|RETRYING} run({@code idx_ai_runs_stale_lease}) 중 deadline 전인 것.
     * deadline이 지난 run은 deadline sweep이 timeout으로 끝낸다. CANCELING은 취소 경로(1.84) 소유라 고르지 않는다.
     */
    public List<UUID> findStale(int limit) {
        return findStale(limit, List.of());
    }

    /** {@link #findStale(int)}에서 {@code excluded}(이 인스턴스에서 worker가 도는 run)를 뺀다. */
    public List<UUID> findStale(int limit, Collection<UUID> excluded) {
        String ids = excluded.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
        return jdbc.queryForList("""
                SELECT run_id FROM ai_runs
                WHERE status IN ('RUNNING', 'RETRYING') AND attempt >= 1 AND lease_expires_at <= now()
                  AND request_deadline_at > now() AND run_id <> ALL (CAST(? AS uuid[]))
                ORDER BY lease_expires_at
                LIMIT ?
                """, UUID.class, ids, limit);
    }

    /**
     * coordinator lease를 쥔 채로 stale run의 lease를 인수한다. attempt·fence는 그대로(새 attempt 금지)이고
     * {@code recovery_count}만 1 오른다. 조건부 UPDATE라 동시 인수·heartbeat 재개·terminal·취소 전환과 겹치면 하나만 이긴다.
     * 비어 있으면 인수하지 않았다(이미 다른 worker·경로가 맡음, lease 보유자 아님).
     */
    public Optional<StaleRun> takeOver(UUID runId, String owner, Duration leaseTtl) {
        return takeOver(runId, owner, leaseTtl, () -> false, CLAIM_LOCK_TIMEOUT);
    }

    /** 종료 중단 조건(연결 획득 후·커밋 직전 재검사 + rollback)과 DB timeout을 적용하는 coordinator stale 인수. */
    public Optional<StaleRun> takeOver(UUID runId, String owner, Duration leaseTtl,
            BooleanSupplier shouldAbort, Duration timeout) {
        if (aborted(shouldAbort) || isExhausted(timeout)) {
            return Optional.empty();
        }
        try {
            return tx.execute(status -> {
                if (aborted(shouldAbort)) {
                    status.setRollbackOnly();
                    return Optional.<StaleRun>empty();
                }
                applyBoundedTimeouts(timeout);
                if (jdbc.queryForList(HOLD_LEASE, Integer.class, COORDINATOR, owner).isEmpty()) {
                    return Optional.<StaleRun>empty();
                }
                List<StaleRun> taken = jdbc.query(TAKE_OVER, (rs, i) -> new StaleRun(
                        new ClaimedRun(runId, rs.getInt("attempt"), rs.getString("fence_token")),
                        rs.getInt("recovery_count")), runId, owner, seconds(leaseTtl));
                if (aborted(shouldAbort)) {
                    status.setRollbackOnly();
                    return Optional.<StaleRun>empty();
                }
                return taken.stream().findFirst();
            });
        } catch (RuntimeException e) {
            if (aborted(shouldAbort) || RunDispatchReservationStore.isLockTimeout(e)) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * 이 attempt의 Brain source event(Activity·terminal)가 저장돼 있는지. 있으면 Brain이 그 요청을 등록·시작했던 것이다 —
     * 그 뒤 status가 absent면 미시작이 아니라 실행 소실이다(같은 요청을 보내면 새 graph가 시작된다).
     */
    public boolean hasBrainEvents(ClaimedRun run) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ai_run_events WHERE run_id = ? AND attempt = ? AND source_event_id IS NOT NULL)
                """, Boolean.class, run.runId(), run.attempt());
        return Boolean.TRUE.equals(exists);
    }

    /** 인수한 stale run과 인수 뒤 누적 회수 횟수. */
    public record StaleRun(ClaimedRun claim, int recoveryCount) {
    }

    private static double seconds(Duration duration) {
        return duration.toNanos() / 1_000_000_000.0;
    }
}
