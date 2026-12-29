package com.proovy.domain.run.coordinator;

import com.proovy.domain.run.coordinator.RunClaimStore.StaleRun;
import com.proovy.domain.run.coordinator.RunExecution.Mode;
import com.proovy.domain.run.coordinator.RunExecution.StopReason;
import com.proovy.domain.run.dispatch.RunRuntimeCleanupService;
import com.proovy.domain.run.terminal.RunTerminalService;
import com.proovy.domain.run.terminal.TerminalSettlement;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

/**
 * 단일 Server run coordinator(task 1.83, docs/plan/05·09). 브라우저 연결과 독립적으로 commit된 PENDING run을 claim해
 * 전역 유한 슬롯 안에서 Brain에 위임하고 결과를 1.80 event store·1.82 terminal 확정으로 넘긴다.
 * <h2>단일 coordinator</h2>
 * DB coordinator lease({@code run_coordinator_leases})를 가진 인스턴스 하나만 claim·deadline sweep을 한다. lease가 없는
 * 인스턴스는 passive로 남아 heartbeat 주기마다 lease를 다시 시도한다. claim transaction은 lease를 {@code FOR SHARE}로
 * 다시 확인하므로 lease가 넘어간 뒤의 claim은 없다.
 * <h2>전역 슬롯</h2>
 * 빈 슬롯 = min(로컬 semaphore, {@code maxConcurrentRuns} − DB의 비terminal 실행 수({@code attempt >= 1},
 * RUNNING·RETRYING·CANCELING, lease 무관)). 다른 인스턴스·이전 프로세스·heartbeat가 끊긴 실행도 terminal이 될 때까지
 * 슬롯을 차지한다(Brain에서 아직 돌 수 있다). dispatch는 lock으로 한 번에 하나만 돈다. 슬롯이 없으면 run은 PENDING으로
 * 남는다. worker pool의 대기열은 semaphore가 상한을 지키므로 길이가 0..max로 유한하다(슬롯 반환 직후 thread가 아직
 * 비지 않은 순간에도 다음 run을 거부하지 않는다). Brain의 503 capacity는 슬롯의 대체물이 아니라 재전송 대상이다.
 * <h2>슬롯 해제</h2>
 * 로컬 permit은 worker가 끝날 때 항상 반환한다: terminal 확정(SETTLED), 이 attempt가 현재가 아님(OBSOLETE: 다른 terminal·
 * CANCELING·fence 교체), 멈춤(STOPPED: 종료·lease 상실), 로컬 오류(LOCAL_ERROR). OBSOLETE·STOPPED·LOCAL_ERROR에서 run이
 * 아직 비terminal이면 heartbeat는 멈추지만 전역 슬롯은 DB 수로 계속 차지한다 — terminal이 되어야 풀린다.
 * <h2>stale 회수 (1.85)</h2>
 * lease가 만료됐고 이 인스턴스에 worker가 없는 {@code RUNNING|RETRYING} run(이전 프로세스·종료·lease 상실·로컬 오류)을
 * 같은 attempt·fence로 인수해 status부터 수습한다({@link RunExecution.Mode#RECOVER}). 인수 worker도 로컬 permit을 잡는다.
 * 전역 슬롯은 그 run이 이미 비terminal 수로 차지하고 있어 새로 세지 않는다. CANCELING은 취소 경로(1.84) 소유라 고르지 않는다.
 * <h2>스레드</h2>
 * 내부 executor 두 개(control: claim·heartbeat·sweep, worker: run별)이며 Spring bean으로 노출하지 않는다 — 전역 기본
 * {@code taskScheduler}·{@code applicationTaskExecutor}를 바꾸지 않기 위해서다. 스레드 이름은 {@code runCoordinator-*}.
 */
@Slf4j
public class RunCoordinator implements SmartLifecycle {

    private static final int DEADLINE_BATCH = 50;
    /** web server stop({@code DEFAULT_PHASE - 2048}) 뒤, cancel finalizer({@code DEFAULT_PHASE - 4096}) 앞. */
    public static final int LIFECYCLE_PHASE = SmartLifecycle.DEFAULT_PHASE - 3072;

    /** cloud-tasks 워커 동기 실행 결과(task 2.38). */
    public enum WakeExecutionOutcome {
        /** 실행을 마쳤다(호출자는 DB 최종 상태가 terminal인지 재확인한다). */
        COMPLETED_STEP,
        /** 전역 DB 슬롯 또는 로컬 permit이 포화 상태다(HTTP 429). */
        SATURATED,
        /** 다른 워커(또는 이 인스턴스)가 활성 lease를 보유 중이다(HTTP 503). */
        LIVE_LEASE,
        /** 종료 중이거나 일시 오류·비terminal 잔존 상태다(HTTP 503). */
        NONTERMINAL_RETRY
    }

    private final RunCoordinatorProperties properties;
    private final RunClaimStore claims;
    private final RunTerminalService terminals;
    private final RunExecution.Dependencies dependencies;
    private final RunCoordinatorMetrics metrics;
    private final boolean pollingEnabled;
    private final RunRuntimeCleanupService runtimeCleanupService;
    private final String owner;
    private final Semaphore slots;
    private final Map<UUID, RunExecution> executions = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean leader = new AtomicBoolean();
    private final AtomicBoolean dispatchQueued = new AtomicBoolean();
    private final ReentrantLock dispatchLock = new ReentrantLock();
    private final AtomicBoolean redispatch = new AtomicBoolean();
    private final Object lifecycleLock = new Object();
    private final Object executionFinishMonitor = new Object();
    private final Set<Thread> claimPhaseThreads = new HashSet<>();  // guarded by lifecycleLock
    private final Set<Thread> activeWakeThreads = ConcurrentHashMap.newKeySet();
    private int activeWakeEntries;
    private volatile long stopDeadlineNanos;

    private ScheduledExecutorService control;
    private ThreadPoolExecutor workers;

    RunCoordinator(RunCoordinatorProperties properties, RunClaimStore claims, RunTerminalService terminals,
            RunExecution.Dependencies dependencies, RunCoordinatorMetrics metrics) {
        this(properties, claims, terminals, dependencies, metrics, true, null);
    }

    RunCoordinator(RunCoordinatorProperties properties, RunClaimStore claims, RunTerminalService terminals,
            RunExecution.Dependencies dependencies, RunCoordinatorMetrics metrics, boolean pollingEnabled) {
        this(properties, claims, terminals, dependencies, metrics, pollingEnabled, null);
    }

    RunCoordinator(RunCoordinatorProperties properties, RunClaimStore claims, RunTerminalService terminals,
            RunExecution.Dependencies dependencies, RunCoordinatorMetrics metrics, boolean pollingEnabled,
            RunRuntimeCleanupService runtimeCleanupService) {
        this.properties = properties;
        this.claims = claims;
        this.terminals = terminals;
        this.dependencies = dependencies;
        this.metrics = metrics;
        this.pollingEnabled = pollingEnabled;
        this.runtimeCleanupService = runtimeCleanupService;
        this.owner = dependencies.owner();
        this.slots = new Semaphore(properties.maxConcurrentRuns());
        metrics.gauges(executions::size, properties.maxConcurrentRuns(), () -> leader.get() ? 1 : 0);
    }

    // ------------------------------------------------------------------
    // lifecycle
    // ------------------------------------------------------------------

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            stopDeadlineNanos = 0L;
            int max = properties.maxConcurrentRuns();
            control = Executors.newScheduledThreadPool(2, threads("runCoordinator-control-"));
            workers = workerPool(max);
            log.info("run coordinator starting: owner={}, maxConcurrentRuns={}, brainCapacity={}, pollingEnabled={}",
                    owner, max, properties.brainCapacity().total(), pollingEnabled);
            control.scheduleWithFixedDelay(guarded("heartbeat", this::heartbeat), 0,
                    properties.heartbeatInterval().toMillis(), TimeUnit.MILLISECONDS);
            if (pollingEnabled) {
                control.scheduleWithFixedDelay(guarded("dispatch", this::dispatch), properties.pollInterval().toMillis(),
                        properties.pollInterval().toMillis(), TimeUnit.MILLISECONDS);
                control.scheduleWithFixedDelay(guarded("deadline", this::sweepDeadlines),
                        properties.deadlineSweepInterval().toMillis(), properties.deadlineSweepInterval().toMillis(),
                        TimeUnit.MILLISECONDS);
                control.scheduleWithFixedDelay(guarded("recovery", this::recoverStale),
                        properties.recovery().interval().toMillis(), properties.recovery().interval().toMillis(),
                        TimeUnit.MILLISECONDS);
            }
        }
    }

    /**
     * claim을 멈추고 coordinator lease를 유한 예산 안에서 내놓은 뒤 worker에 멈춤 신호를 보낸다.
     * {@code lifecycleLock}으로 stop과 동기 wake 등록 사이의 경합을 직렬화해 stop 이후 무신호 실행 진입을 원천 차단한다.
     */
    @Override
    public void stop() {
        List<RunExecution> snapshot;
        long deadline;
        synchronized (lifecycleLock) {
            if (!running.compareAndSet(true, false)) {
                return;
            }
            deadline = System.nanoTime() + properties.shutdownTimeout().toNanos();
            stopDeadlineNanos = deadline;
            snapshot = List.copyOf(executions.values());
            // Deliver claim interrupts before a committed wake can leave the claim phase and expire its lease.
            claimPhaseThreads.forEach(Thread::interrupt);
        }
        control.shutdownNow();
        try {
            // 진행 중인 heartbeat·claim이 끝난 뒤에 worker를 멈춘다 — 늦은 heartbeat가 만료시킨 lease를 되살리지 않게.
            if (!control.awaitTermination(remaining(deadline) / 3, TimeUnit.NANOSECONDS)) {
                log.warn("run coordinator control tasks did not stop in time");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            // worker 대기보다 먼저 유한 예산 안에서 lease를 내놓는다(블로킹 DB 장애에서도 shutdownTimeout 초과 금지).
            leader.set(false);
            if (pollingEnabled) {
                releaseCoordinatorLeaseWithinBudget(deadline);
            }
        }
        // stop 직전 스냅샷 + control 종료 중 등록된 실행 모두에 단일 종료 deadline과 함께 SHUTDOWN 신호를 보낸다.
        snapshot.forEach(execution -> execution.stop(StopReason.SHUTDOWN, deadline));
        executions.values().forEach(execution -> execution.stop(StopReason.SHUTDOWN, deadline));
        workers.shutdown();
        try {
            if (!workers.awaitTermination(remaining(deadline), TimeUnit.NANOSECONDS)) {
                log.warn("run coordinator workers did not stop in time: remaining={}", executions.size());
                workers.shutdownNow();
            }
            // cloud-tasks 워커는 HTTP 스레드에서 동기 실행되므로 DB claim 진입~lease 만료(finally)가 모두 끝날 때까지 대기한다.
            synchronized (executionFinishMonitor) {
                while (!executions.isEmpty() || activeWakeEntries > 0) {
                    long remainingNanos = remaining(deadline);
                    if (remainingNanos == 0) {
                        log.warn("sync wake executions did not finish in time: remaining={}, activeWakeEntries={}",
                                executions.size(), activeWakeEntries);
                        // 종료 예산 소진 시 남아 있는 동기 wake 스레드도 인터럽트해 연결 풀 대기·늦은 DB 쓰기를 끊는다.
                        List.copyOf(activeWakeThreads).forEach(Thread::interrupt);
                        break;
                    }
                    TimeUnit.NANOSECONDS.timedWait(executionFinishMonitor,
                            Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(50)));
                }
            }
            // A local poll claim can finish JDBC commit after shutdown begins too.
            control.awaitTermination(remaining(deadline), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workers.shutdownNow();
            // An interrupted stopper leaves synchronous wakes their remaining time to hand off committed leases.
            if (remaining(deadline) == 0) {
                List.copyOf(activeWakeThreads).forEach(Thread::interrupt);
            }
        }
        log.info("run coordinator stopped: owner={}", owner);
    }

    private void releaseCoordinatorLeaseWithinBudget(long deadline) {
        long budgetNs = Math.min(remaining(deadline) / 2, TimeUnit.MILLISECONDS.toNanos(750));
        if (budgetNs <= 0) {
            log.warn("skipping coordinator lease release: shutdown budget exhausted");
            return;
        }
        long releaseDeadline = System.nanoTime() + budgetNs;
        Duration dbTimeout = Duration.ofMillis(Math.max(50L, TimeUnit.NANOSECONDS.toMillis(budgetNs)));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread releaseThread = new Thread(() -> {
            try {
                claims.releaseCoordinatorLeaseBounded(owner, dbTimeout,
                        () -> System.nanoTime() >= releaseDeadline);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "runCoordinator-shutdown-release");
        releaseThread.setDaemon(true);
        releaseThread.start();
        try {
            long joinMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(budgetNs));
            releaseThread.join(joinMs);
            if (releaseThread.isAlive()) {
                releaseThread.interrupt();
                log.warn("coordinator lease release timed out and interrupted within shutdown budget ({}ms)",
                        dbTimeout.toMillis());
            } else if (failure.get() != null) {
                log.warn("coordinator lease release failed: cause={}", failure.get().getClass().getSimpleName());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            releaseThread.interrupt();
        }
    }

    private Duration remainingStopBudget(Duration cap) {
        long deadline = stopDeadlineNanos;
        if (deadline <= 0L) {
            return cap;
        }
        long remNs = remaining(deadline);
        if (remNs <= 0L) {
            return Duration.ZERO;
        }
        Duration rem = Duration.ofNanos(remNs);
        return rem.compareTo(cap) < 0 ? rem : cap;
    }

    private boolean isStopBudgetExhausted() {
        long deadline = stopDeadlineNanos;
        return deadline > 0L && System.nanoTime() >= deadline;
    }

    private void expireLeaseWithinStopBudget(ClaimedRun claim) {
        Duration budget = remainingStopBudget(Duration.ofMillis(500));
        if (budget.isZero() || budget.isNegative()) {
            log.warn("skipping lease expiry: shutdown budget exhausted, runId={}", claim.runId());
            return;
        }
        // Shutdown interrupted the claim thread. Allow this compensating write to use the remaining budget.
        boolean interrupted = Thread.interrupted();
        try {
            claims.expireLeaseBounded(claim, owner, budget, this::isStopBudgetExhausted);
        } catch (RuntimeException e) {
            log.warn("lease expiry failed: runId={}, cause={}", claim.runId(), e.getClass().getSimpleName());
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static long remaining(long deadline) {
        return Math.max(0, deadline - System.nanoTime());
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return LIFECYCLE_PHASE;
    }

    // ------------------------------------------------------------------
    // 1.84·1.85 hook
    // ------------------------------------------------------------------

    /** 이 인스턴스에서 그 run의 worker가 돌고 있는지(1.85: 살아 있는 worker가 있는 run은 stale 회수 대상이 아니다). */
    public boolean isExecuting(UUID runId) {
        return executions.containsKey(runId);
    }

    /**
     * 그 run의 로컬 stream 소비를 멈춘다(슬롯 반환, Brain 실행은 계속). 1.84가 CANCELING 뒤 cancel 확인을 직접 맡거나
     * 다른 경로가 terminal을 확정한 뒤 부른다. 부르지 않아도 worker는 heartbeat 실패(lease·fence·terminal)나
     * NOT_ACCEPTING terminal로 스스로 끝난다.
     */
    public boolean release(UUID runId) {
        RunExecution execution = executions.get(runId);
        if (execution == null) {
            return false;
        }
        execution.stop(StopReason.FINISHED_ELSEWHERE);
        return true;
    }

    /** 이 인스턴스가 coordinator lease를 가졌는지. */
    public boolean isLeader() {
        return leader.get();
    }

    /** 지금 이 인스턴스가 쓰는 전역 슬롯 수. */
    public int slotsInUse() {
        return properties.maxConcurrentRuns() - slots.availablePermits();
    }

    String owner() {
        return owner;
    }

    Collection<RunExecution> executions() {
        return executions.values();
    }

    // ------------------------------------------------------------------
    // 주기 작업
    // ------------------------------------------------------------------

    /** coordinator lease 갱신(폴링 모드) + 실행 중 run lease 갱신. lease를 잃은 run의 worker는 멈춘다. */
    void heartbeat() {
        if (pollingEnabled) {
            boolean held;
            try {
                held = claims.acquireCoordinatorLease(owner, properties.leaseTtl());
            } catch (RuntimeException e) {
                // 갱신을 확인하지 못했으면 claim을 멈춘다. run lease 갱신은 아래에서 따로 계속한다.
                held = false;
                metrics.error("coordinator_lease");
                log.warn("coordinator lease renewal failed: cause={}", e.getClass().getSimpleName());
            }
            if (leader.getAndSet(held) != held) {
                if (held) {
                    log.info("run coordinator lease acquired: owner={}", owner);
                } else {
                    log.warn("run coordinator lease held by another instance; this instance stays passive: owner={}",
                            owner);
                }
            }
        }
        for (RunExecution execution : executions.values()) {
            if (execution.stopReason() != null) {
                continue;
            }
            try {
                if (!claims.heartbeat(execution.claim(), owner, properties.leaseTtl())) {
                    metrics.heartbeatLost();
                    log.info("run lease no longer held: runId={}", execution.claim().runId());
                    execution.stop(StopReason.LEASE_LOST);
                }
            } catch (RuntimeException e) {
                // 한 번의 갱신 실패는 lease TTL이 흡수한다. 다음 주기에 다시 시도한다.
                metrics.error("heartbeat");
                log.warn("run heartbeat failed: runId={}, cause={}", execution.claim().runId(),
                        e.getClass().getSimpleName());
            }
        }
    }

    /** 빈 슬롯만큼 PENDING run을 claim해 worker를 시작한다. */
    void dispatch() {
        dispatchQueued.set(false);
        if (!running.get() || !leader.get()) {
            return;
        }
        // 주기 dispatch와 슬롯 반환 뒤 dispatch가 겹쳐 같은 DB 수로 각자 claim하면 전역 상한을 넘는다. 한 번에 하나만 돈다.
        // 기다리지 않는다(control thread를 묶으면 heartbeat·sweep이 늦어진다): 이미 돌고 있으면 다시 돌라고 표시만 하고,
        // 잡고 있는 쪽이 끝난 뒤 한 번 더 돈다.
        do {
            if (!dispatchLock.tryLock()) {
                redispatch.set(true);
                return;
            }
            try {
                redispatch.set(false);
                dispatchLocked();
            } finally {
                dispatchLock.unlock();
            }
        } while (redispatch.get() && running.get() && leader.get());
    }

    private void dispatchLocked() {
        int free = Math.min(slots.availablePermits(),
                properties.maxConcurrentRuns() - claims.countActiveExecutions());
        for (int i = 0; i < free && running.get(); i++) {
            if (!slots.tryAcquire()) {
                return;
            }
            Optional<ClaimedRun> claimed;
            try {
                claimed = claims.claimNext(owner, newFence(), properties.leaseTtl(),
                        properties.minDispatchRemaining(), properties.maxConcurrentRuns(),
                        () -> !running.get(), RunClaimStore.CLAIM_LOCK_TIMEOUT);
            } catch (RuntimeException e) {
                slots.release();
                throw e;
            }
            if (claimed.isEmpty()) {
                slots.release();
                return;
            }
            launch(claimed.get());
        }
    }

    /** 요청 deadline이 지난 run을 timeout 실패·보상으로 끝낸다(PENDING 대기 중 포함). */
    void sweepDeadlines() {
        if (!running.get() || !leader.get()) {
            return;
        }
        List<UUID> expired = claims.findDeadlinePassed(DEADLINE_BATCH);
        for (UUID runId : expired) {
            // 한 run의 실패가 batch를 막지 않게 run별로 처리한다(같은 run이 매 주기 맨 앞에 와도 나머지는 진행).
            try {
                TerminalSettlement settlement = terminals.expireDeadline(runId);
                if (settlement.outcome() == TerminalSettlement.Outcome.COMMITTED) {
                    metrics.deadlineExpired();
                    log.info("run deadline expired: runId={}", runId);
                    claims.reserveRuntimeCleanup(runId, properties.runtimeCleanupDelay());
                    RunExecution execution = executions.get(runId);
                    if (execution != null) {
                        execution.stop(StopReason.FINISHED_ELSEWHERE);
                    }
                }
            } catch (RuntimeException e) {
                metrics.error("deadline");
                log.warn("deadline expiry failed: runId={}, cause={}", runId, e.getClass().getSimpleName());
            }
        }
        // local-poll 모드에서는 리더의 주기 sweep이 기한 도래한 Brain runtime cleanup outbox도 자동 소비한다.
        if (runtimeCleanupService != null && running.get()) {
            try {
                runtimeCleanupService.drainDueCleanups(DEADLINE_BATCH, Instant.now().plusSeconds(2));
            } catch (RuntimeException e) {
                metrics.error("runtime_cleanup");
                log.warn("runtime cleanup drain failed: cause={}", e.getClass().getSimpleName());
            }
        }
    }

    /**
     * lease가 만료된 stale run을 같은 attempt·fence로 인수해 status 수습 worker를 띄운다. 살아 있는 로컬 worker가 있는 run
     * (heartbeat만 늦은 경우)은 건너뛴다. 로컬 permit이 없으면 다음 주기로 미룬다. 인수 횟수가 한도를 넘은 run은 저장
     * terminal 확인 한 번만 한다({@link Mode#FINAL_CHECK}). 이 작업만 비PENDING run의 worker를 띄우므로 같은 run의 로컬
     * worker가 겹치지 않는다(주기 작업은 자기와 겹쳐 돌지 않는다).
     */
    void recoverStale() {
        if (!running.get() || !leader.get()) {
            return;
        }
        RunCoordinatorProperties.Recovery policy = properties.recovery();
        // 이 인스턴스에서 아직 도는 worker의 run은 SQL에서 뺀다(앞쪽 batch가 그런 행으로 차서 뒤 후보가 가려지지 않게).
        for (UUID runId : claims.findStale(policy.batch(), executions.keySet())) {
            if (!running.get()) {
                return;
            }
            if (executions.containsKey(runId)) {
                continue;
            }
            if (!slots.tryAcquire()) {
                metrics.recovery("NO_PERMIT");
                return;
            }
            Optional<StaleRun> taken;
            try {
                taken = claims.takeOver(runId, owner, properties.leaseTtl(),
                        () -> !running.get(), RunClaimStore.CLAIM_LOCK_TIMEOUT);
            } catch (RuntimeException e) {
                slots.release();
                metrics.error("recovery");
                log.warn("stale run takeover failed: runId={}, cause={}", runId, e.getClass().getSimpleName());
                continue;
            }
            if (taken.isEmpty()) {
                // heartbeat 재개·terminal·취소·다른 인수자가 먼저였다.
                slots.release();
                metrics.recovery("NOT_TAKEN");
                continue;
            }
            StaleRun stale = taken.get();
            if (!running.get()) {
                // 종료와 겹쳤다: 남은 종료 예산 안에서 lease를 만료시켜 다음 인스턴스에 넘긴다.
                slots.release();
                metrics.recovery("ABANDONED_STOPPING");
                expireLeaseWithinStopBudget(stale.claim());
                return;
            }
            Mode mode = stale.recoveryCount() > policy.maxRecoveries() ? Mode.FINAL_CHECK : Mode.RECOVER;
            metrics.recovery(mode == Mode.RECOVER ? "TAKEN" : "LIMIT_EXCEEDED");
            log.info("stale run taken over: runId={}, attempt={}, recoveryCount={}, mode={}", runId,
                    stale.claim().attempt(), stale.recoveryCount(), mode);
            launch(stale.claim(), mode);
        }
    }

    private void launch(ClaimedRun claim) {
        metrics.claimed();
        log.info("run claimed: runId={}, attempt={}", claim.runId(), claim.attempt());
        launch(claim, Mode.DISPATCH);
    }

    private void launch(ClaimedRun claim, Mode mode) {
        RunExecution execution = new RunExecution(claim, mode, dependencies, this::finished);
        boolean registered;
        synchronized (lifecycleLock) {
            registered = running.get();
            if (registered) {
                executions.put(claim.runId(), execution);
            }
        }
        if (!registered) {
            slots.release();
            if (mode != Mode.DISPATCH) {
                metrics.recoveryFinished(RunExecution.Result.STOPPED);
            }
            expireLeaseWithinStopBudget(claim);
            return;
        }
        try {
            workers.execute(execution);
        } catch (RejectedExecutionException e) {
            // 대기열이 유한하지 않으므로 pool이 종료될 때(stop과 겹친 claim)만 일어난다. 정상 run을 실패시키지 않고
            // claim도 되돌리지 않는다: lease를 만료시켜 회수(1.85) 대상으로 남긴다. run은 terminal까지 슬롯을 차지한다.
            executions.remove(claim.runId());
            slots.release();
            metrics.error("launch");
            if (mode != Mode.DISPATCH) {
                metrics.recoveryFinished(RunExecution.Result.STOPPED);
            }
            log.warn("run worker not started (coordinator stopping): runId={}", claim.runId());
            expireLeaseWithinStopBudget(claim);
        }
    }

    /**
     * cloud-tasks 인증 워커 HTTP 요청 수명 안에서 단건 run을 동기 실행(신규 claim 또는 만료 lease 인수)한다.
     * 기존 {@link RunClaimStore} 조건부 claim·전역 슬롯·fencing·heartbeat·{@link RunExecution} 엔진을 그대로 재사용한다.
     */
    public WakeExecutionOutcome executeSynchronouslyForWake(UUID runId) {
        Thread current = Thread.currentThread();
        synchronized (lifecycleLock) {
            if (!running.get()) {
                return WakeExecutionOutcome.NONTERMINAL_RETRY;
            }
            activeWakeThreads.add(current);
            claimPhaseThreads.add(current);
            synchronized (executionFinishMonitor) {
                activeWakeEntries++;
            }
        }
        try {
            if (executions.containsKey(runId)) {
                return WakeExecutionOutcome.LIVE_LEASE;
            }
            if (!slots.tryAcquire()) {
                return WakeExecutionOutcome.SATURATED;
            }
            ClaimedRun claimed = null;
            Mode mode = null;
            boolean saturated = false;
            boolean permitHandedOff = false;
            try {
                try {
                    if (!running.get()) {
                        return WakeExecutionOutcome.NONTERMINAL_RETRY;
                    }
                    // 1) 공유 DB 잠금 아래 전역 슬롯 상한 + PENDING 단건 claim을 한 트랜잭션으로 원자 수행
                    RunClaimStore.ClaimByIdResult pending = claims.claimById(runId, owner, newFence(),
                            properties.leaseTtl(), properties.minDispatchRemaining(), properties.maxConcurrentRuns(),
                            () -> !running.get(), RunClaimStore.CLAIM_LOCK_TIMEOUT);
                    // CLAIMED means JDBC committed. Preserve it through the shutdown handoff below.
                    if (pending.outcome() == RunClaimStore.ClaimByIdOutcome.STOPPING) {
                        return WakeExecutionOutcome.NONTERMINAL_RETRY;
                    }
                    if (pending.outcome() == RunClaimStore.ClaimByIdOutcome.CLAIMED) {
                        claimed = pending.claim();
                        mode = Mode.DISPATCH;
                        metrics.claimed();
                        log.info("run claimed by wake worker: runId={}, attempt={}", claimed.runId(), claimed.attempt());
                    } else if (pending.outcome() == RunClaimStore.ClaimByIdOutcome.LOCK_CONTENDED) {
                        return WakeExecutionOutcome.NONTERMINAL_RETRY;
                    } else if (pending.outcome() == RunClaimStore.ClaimByIdOutcome.SATURATED) {
                        saturated = true;
                    }
                    // 2) PENDING이 아니었으면 stop 미개시 상태에서만 만료된 stale RUNNING|RETRYING 인수 시도
                    if (claimed == null) {
                        if (!running.get()) {
                            return WakeExecutionOutcome.NONTERMINAL_RETRY;
                        }
                        Optional<StaleRun> stale = claims.takeOverById(runId, owner, properties.leaseTtl(),
                                () -> !running.get(), RunClaimStore.CLAIM_LOCK_TIMEOUT);
                        if (!running.get() && stale.isEmpty()) {
                            return WakeExecutionOutcome.NONTERMINAL_RETRY;
                        }
                        if (stale.isPresent()) {
                            claimed = stale.get().claim();
                            mode = stale.get().recoveryCount() > properties.recovery().maxRecoveries()
                                    ? Mode.FINAL_CHECK : Mode.RECOVER;
                            metrics.recovery(mode == Mode.RECOVER ? "TAKEN" : "LIMIT_EXCEEDED");
                            log.info("stale run taken over by wake worker: runId={}, attempt={}, recoveryCount={}, mode={}",
                                    runId, claimed.attempt(), stale.get().recoveryCount(), mode);
                        }
                    }
                    if (claimed == null) {
                        if (!running.get()) {
                            return WakeExecutionOutcome.NONTERMINAL_RETRY;
                        }
                        if (saturated || claims.countActiveExecutions() >= properties.maxConcurrentRuns()) {
                            return WakeExecutionOutcome.SATURATED;
                        }
                        return WakeExecutionOutcome.LIVE_LEASE;
                    }
                } catch (RuntimeException e) {
                    if (!running.get()) {
                        Thread.interrupted();
                        return WakeExecutionOutcome.NONTERMINAL_RETRY;
                    }
                    throw e;
                }
                RunExecution execution = new RunExecution(claimed, mode, dependencies, this::finishedSync);
                boolean stoppingBeforeRegister = false;
                boolean alreadyLive = false;
                synchronized (lifecycleLock) {
                    claimPhaseThreads.remove(current);
                    if (!running.get()) {
                        stoppingBeforeRegister = true;
                    } else if (executions.putIfAbsent(claimed.runId(), execution) != null) {
                        alreadyLive = true;
                    }
                }
                if (stoppingBeforeRegister) {
                    expireLeaseWithinStopBudget(claimed);
                    return WakeExecutionOutcome.NONTERMINAL_RETRY;
                }
                if (alreadyLive) {
                    return WakeExecutionOutcome.LIVE_LEASE;
                }
                permitHandedOff = true;
                execution.run();
                return execution.result() == RunExecution.Result.SETTLED
                        ? WakeExecutionOutcome.COMPLETED_STEP : WakeExecutionOutcome.NONTERMINAL_RETRY;
            } finally {
                if (!permitHandedOff) {
                    slots.release();
                }
            }
        } finally {
            synchronized (lifecycleLock) {
                claimPhaseThreads.remove(current);
            }
            activeWakeThreads.remove(current);
            synchronized (executionFinishMonitor) {
                activeWakeEntries = Math.max(0, activeWakeEntries - 1);
                executionFinishMonitor.notifyAll();
            }
        }
    }

    private void finishedSync(RunExecution execution) {
        executions.remove(execution.claim().runId(), execution);
        slots.release();
        if (execution.mode() != Mode.DISPATCH) {
            metrics.recoveryFinished(execution.result());
        }
        synchronized (executionFinishMonitor) {
            executionFinishMonitor.notifyAll();
        }
    }

    private void finished(RunExecution execution) {
        executions.remove(execution.claim().runId(), execution);
        slots.release();
        if (execution.mode() != Mode.DISPATCH) {
            metrics.recoveryFinished(execution.result());
        }
        // 반환한 슬롯을 다음 PENDING run이 poll 주기를 기다리지 않고 쓰게 한다.
        if (pollingEnabled && running.get() && dispatchQueued.compareAndSet(false, true)) {
            try {
                control.execute(guarded("dispatch", this::dispatch));
            } catch (RejectedExecutionException ignored) {
                dispatchQueued.set(false);
            }
        }
    }

    /**
     * 고정 크기 worker pool. 대기열 길이는 semaphore(전역 슬롯)가 상한을 지킨다 — permit은 run 하나당 하나이고 worker가
     * 끝날 때 반환되므로, 반환 직후 thread가 아직 비지 않았을 때 들어온 run은 거부되지 않고 잠깐 대기열에서 기다린다.
     */
    static ThreadPoolExecutor workerPool(int size) {
        return new ThreadPoolExecutor(size, size, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                threads("runCoordinator-worker-"));
    }

    private Runnable guarded(String stage, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                metrics.error(stage);
                log.warn("run coordinator {} failed: cause={}", stage, e.getClass().getSimpleName());
            }
        };
    }

    private static String newFence() {
        return "fence-" + UUID.randomUUID();
    }

    private static ThreadFactory threads(String prefix) {
        AtomicInteger sequence = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
