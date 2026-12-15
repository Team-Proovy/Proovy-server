package com.proovy.domain.run.coordinator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.proovy.domain.run.cancel.RunCancelFinalizer;
import com.proovy.domain.run.cancel.RunCancelProperties;
import com.proovy.global.infra.brain.BrainClientProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** {@code proovy.run.coordinator.*} 기동 검사: 전역 슬롯 ≤ Brain 배포 상한, lease·heartbeat 관계, 재전달 한도. */
class RunCoordinatorPropertiesTest {

    @Test
    void defaultsMatchPlanStartingValues() {
        RunCoordinatorProperties properties = bind(Map.of());
        assertThat(properties.enabled()).isFalse();
        assertThat(properties.maxConcurrentRuns()).isEqualTo(4);
        assertThat(properties.brainCapacity().total()).isEqualTo(12);
        assertThat(properties.heartbeatInterval()).isEqualTo(Duration.ofSeconds(15));
        assertThat(properties.leaseTtl()).isEqualTo(Duration.ofSeconds(90));
    }

    @Test
    void globalSlotsMustNotExceedBrainDeploymentCapacity() {
        assertThatThrownBy(() -> bind(Map.of(
                "proovy.run.coordinator.max-concurrent-runs", "5",
                "proovy.run.coordinator.brain-capacity.instances", "1",
                "proovy.run.coordinator.brain-capacity.per-instance", "4")))
                .isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("must not exceed brain-capacity");
        assertThat(bind(Map.of("proovy.run.coordinator.max-concurrent-runs", "12")).maxConcurrentRuns())
                .isEqualTo(12);
    }

    @Test
    void leaseMustOutliveSeveralHeartbeats() {
        assertThatThrownBy(() -> bind(Map.of(
                "proovy.run.coordinator.heartbeat-interval", "15s",
                "proovy.run.coordinator.lease-ttl", "30s")))
                .rootCause().hasMessageContaining("lease-ttl");
    }

    @Test
    void redeliveryIsBoundedWithCappedExponentialBackoff() {
        RunCoordinatorProperties.Redelivery redelivery = bind(Map.of()).redelivery();
        assertThat(redelivery.maxResends()).isEqualTo(6);
        assertThat(redelivery.backoff(1)).isEqualTo(Duration.ofSeconds(1));
        assertThat(redelivery.backoff(2)).isEqualTo(Duration.ofSeconds(2));
        assertThat(redelivery.backoff(4)).isEqualTo(Duration.ofSeconds(8));
        assertThat(redelivery.backoff(10)).isEqualTo(Duration.ofSeconds(15));
        assertThatThrownBy(() -> bind(Map.of("proovy.run.coordinator.redelivery.max-resends", "1000")))
                .rootCause().hasMessageContaining("max-resends");
    }

    @Test
    void recoveryIsPeriodicAndBoundedPerRun() {
        RunCoordinatorProperties.Recovery recovery = bind(Map.of()).recovery();
        assertThat(recovery.interval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(recovery.maxRecoveries()).isEqualTo(3);
        assertThat(recovery.batch()).isEqualTo(8);
        assertThatThrownBy(() -> bind(Map.of("proovy.run.coordinator.recovery.max-recoveries", "0")))
                .rootCause().hasMessageContaining("max-recoveries");
        assertThatThrownBy(() -> bind(Map.of("proovy.run.coordinator.recovery.interval", "0s")))
                .rootCause().hasMessageContaining("recovery.interval");
    }

    @Test
    void instanceIdIsRestrictedToLeaseOwnerCharacters() {
        assertThatThrownBy(() -> bind(Map.of("proovy.run.coordinator.instance-id", "bad owner")))
                .rootCause().hasMessageContaining("instance-id");
        assertThat(RunCoordinatorProperties.INSTANCE_ID.matcher(RunCoordinatorConfig.defaultInstanceId()).matches())
                .isTrue();
    }

    @Test
    void coordinatorStopRemainsBoundedUnderBlockedDbAndInterruptsReleaseThread() throws InterruptedException {
        CountDownLatch releaseEntered = new CountDownLatch(1);
        CountDownLatch releaseInterrupted = new CountDownLatch(1);
        RunClaimStore blockedDbClaims = new RunClaimStore(null, null) {
            @Override
            public void releaseCoordinatorLeaseBounded(String owner, Duration timeout, BooleanSupplier shouldAbort) {
                releaseEntered.countDown();
                try {
                    Thread.sleep(3_000);
                } catch (InterruptedException e) {
                    releaseInterrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            }
        };
        RunCoordinatorProperties shortStopProps = shortStopProperties("t238-blocked-db", Duration.ofMillis(600));
        RunCoordinatorMetrics metrics = new RunCoordinatorMetrics(new SimpleMeterRegistry());
        RunExecution.Dependencies deps = new RunExecution.Dependencies(
                null, null, null, blockedDbClaims, null, null, shortStopProps, metrics,
                "t238-blocked-db", Clock.systemUTC());
        RunCoordinator boundedCoordinator = new RunCoordinator(
                shortStopProps, blockedDbClaims, null, deps, metrics, true);

        boundedCoordinator.start();
        long started = System.nanoTime();
        boundedCoordinator.stop();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1_200));
        assertThat(releaseEntered.await(1, TimeUnit.SECONDS))
                .as("coordinator lease release entered the blocked DB stub").isTrue();
        assertThat(releaseInterrupted.await(1, TimeUnit.SECONDS))
                .as("stop() interrupted the blocked coordinator lease release thread").isTrue();
        assertThat(boundedCoordinator.executeSynchronouslyForWake(UUID.randomUUID()))
                .isEqualTo(RunCoordinator.WakeExecutionOutcome.NONTERMINAL_RETRY);
    }

    @Test
    void stopInterruptsWakeBlockedOnConnectionAcquisitionAndBlocksTakeOverEntry() throws Exception {
        CountDownLatch enteredClaim = new CountDownLatch(1);
        AtomicBoolean claimInterrupted = new AtomicBoolean(false);
        AtomicInteger takeOverCalls = new AtomicInteger();
        AtomicInteger countCalls = new AtomicInteger();
        RunClaimStore slowConnectionClaims = new RunClaimStore(null, null) {
            @Override
            public ClaimByIdResult claimById(UUID runId, String owner, String fenceToken, Duration leaseTtl,
                    Duration minRemaining, int maxConcurrentRuns, BooleanSupplier shouldAbort, Duration timeout) {
                enteredClaim.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    claimInterrupted.set(true);
                    Thread.currentThread().interrupt();
                    throw new QueryTimeoutException("interrupted waiting for DB connection", e);
                }
                return new ClaimByIdResult(ClaimByIdOutcome.CLAIMED, new ClaimedRun(runId, 1, fenceToken));
            }

            @Override
            public Optional<StaleRun> takeOverById(UUID runId, String owner, Duration leaseTtl,
                    BooleanSupplier shouldAbort, Duration timeout) {
                takeOverCalls.incrementAndGet();
                return Optional.empty();
            }

            @Override
            public int countActiveExecutions() {
                countCalls.incrementAndGet();
                return 0;
            }
        };
        RunCoordinatorProperties shortStopProps = shortStopProperties("t238-conn-wait", Duration.ofMillis(600));
        RunCoordinatorMetrics metrics = new RunCoordinatorMetrics(new SimpleMeterRegistry());
        RunExecution.Dependencies deps = new RunExecution.Dependencies(
                null, null, null, slowConnectionClaims, null, null, shortStopProps, metrics,
                "t238-conn-wait", Clock.systemUTC());
        RunCoordinator coordinator = new RunCoordinator(shortStopProps, slowConnectionClaims, null, deps, metrics, false);
        coordinator.start();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<RunCoordinator.WakeExecutionOutcome> wake = pool.submit(
                    () -> coordinator.executeSynchronouslyForWake(UUID.randomUUID()));
            assertThat(enteredClaim.await(3, TimeUnit.SECONDS)).isTrue();

            long started = System.nanoTime();
            coordinator.stop();
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1_000));
            assertThat(wake.get(3, TimeUnit.SECONDS)).isEqualTo(RunCoordinator.WakeExecutionOutcome.NONTERMINAL_RETRY);
            assertThat(claimInterrupted.get()).isTrue();
            assertThat(takeOverCalls.get()).isZero();
            assertThat(countCalls.get()).isZero();
            assertThat(coordinator.slotsInUse()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void stopBetweenFailedClaimAndTakeOverNeverEntersTakeOver() throws Exception {
        CountDownLatch insideClaim = new CountDownLatch(1);
        CountDownLatch allowClaimReturn = new CountDownLatch(1);
        AtomicInteger takeOverCalls = new AtomicInteger();
        AtomicInteger countCalls = new AtomicInteger();
        RunClaimStore racingClaims = new RunClaimStore(null, null) {
            @Override
            public ClaimByIdResult claimById(UUID runId, String owner, String fenceToken, Duration leaseTtl,
                    Duration minRemaining, int maxConcurrentRuns, BooleanSupplier shouldAbort, Duration timeout) {
                insideClaim.countDown();
                try {
                    allowClaimReturn.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    // stop() 인터럽트가 와도 첫 claim이 NOT_CLAIMABLE을 반환하는 경합 상황을 강제 재현한다.
                    Thread.interrupted();
                }
                return new ClaimByIdResult(ClaimByIdOutcome.NOT_CLAIMABLE, null);
            }

            @Override
            public Optional<StaleRun> takeOverById(UUID runId, String owner, Duration leaseTtl,
                    BooleanSupplier shouldAbort, Duration timeout) {
                takeOverCalls.incrementAndGet();
                return Optional.empty();
            }

            @Override
            public int countActiveExecutions() {
                countCalls.incrementAndGet();
                return 0;
            }
        };
        RunCoordinatorProperties shortStopProps = shortStopProperties("t238-takeover-gate", Duration.ofMillis(600));
        RunCoordinatorMetrics metrics = new RunCoordinatorMetrics(new SimpleMeterRegistry());
        RunExecution.Dependencies deps = new RunExecution.Dependencies(
                null, null, null, racingClaims, null, null, shortStopProps, metrics,
                "t238-takeover-gate", Clock.systemUTC());
        RunCoordinator coordinator = new RunCoordinator(shortStopProps, racingClaims, null, deps, metrics, false);
        coordinator.start();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<RunCoordinator.WakeExecutionOutcome> wake = pool.submit(
                    () -> coordinator.executeSynchronouslyForWake(UUID.randomUUID()));
            assertThat(insideClaim.await(3, TimeUnit.SECONDS)).isTrue();

            long started = System.nanoTime();
            coordinator.stop();
            allowClaimReturn.countDown();
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1_000));
            assertThat(wake.get(3, TimeUnit.SECONDS)).isEqualTo(RunCoordinator.WakeExecutionOutcome.NONTERMINAL_RETRY);
            assertThat(takeOverCalls.get()).as("stop() 이후에는 takeOverById로 절대 진입하지 않는다").isZero();
            assertThat(countCalls.get()).isZero();
        } finally {
            allowClaimReturn.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void cancelFinalizerStopInterruptsBlockedSyncCheckWithinShutdownBudget() throws Exception {
        CountDownLatch enteredInitialQuery = new CountDownLatch(1);
        AtomicBoolean queryInterrupted = new AtomicBoolean(false);
        TransactionTemplate blockingTx = new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                enteredInitialQuery.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    queryInterrupted.set(true);
                    Thread.currentThread().interrupt();
                    throw new QueryTimeoutException("interrupted waiting for DB connection", e);
                }
                return null;
            }
        };
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        RunCancelProperties shortCancelProps = new RunCancelProperties(
                false, Duration.ofSeconds(10), Duration.ofMinutes(2), 10, Duration.ofSeconds(30),
                Duration.ofMillis(500));
        RunCancelFinalizer finalizer = new RunCancelFinalizer(
                null, shortCancelProps, null, blockingTx,
                beans.getBeanProvider(com.proovy.global.infra.brain.BrainRunClient.class),
                beans.getBeanProvider(RunCoordinator.class),
                beans.getBeanProvider(RunCoordinatorProperties.class),
                beans.getBeanProvider(RunClaimStore.class),
                beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                beans.getBeanProvider(com.proovy.domain.run.dispatch.RunDispatchProperties.class));
        finalizer.start();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> checkFuture = pool.submit(() -> finalizer.checkRun(UUID.randomUUID()));
            assertThat(enteredInitialQuery.await(3, TimeUnit.SECONDS)).isTrue();

            long started = System.nanoTime();
            finalizer.stop();
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(900));
            assertThat(checkFuture.get(3, TimeUnit.SECONDS)).isFalse();
            assertThat(queryInterrupted.get()).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    private static RunCoordinatorProperties shortStopProperties(String instanceId, Duration shutdownTimeout) {
        return new RunCoordinatorProperties(
                true, instanceId, 1,
                new RunCoordinatorProperties.BrainCapacity(1, 1),
                Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(30),
                Duration.ofSeconds(10), Duration.ZERO,
                new RunCoordinatorProperties.Redelivery(1, 1, Duration.ofMillis(100), Duration.ofMillis(500)),
                new RunCoordinatorProperties.Recovery(Duration.ofSeconds(10), 1, 1),
                Duration.ZERO, shutdownTimeout);
    }

    @Test
    void gracefulShutdownPhasesAndBudgetsFitInsideCloudRun10SecondGrace() {
        RunCoordinatorProperties coordinator = bind(Map.of());
        RunCancelProperties cancel = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("proovy.run.cancel", RunCancelProperties.class);

        // 종료 순서는 높은 phase부터: Tomcat graceful(-1024) → Tomcat stop(-2048) → RunCoordinator(-3072) → RunCancelFinalizer(-4096)
        assertThat(RunCoordinator.LIFECYCLE_PHASE).isLessThan(SmartLifecycle.DEFAULT_PHASE - 2048);
        assertThat(RunCoordinator.LIFECYCLE_PHASE).isGreaterThan(RunCancelFinalizer.LIFECYCLE_PHASE);
        assertThat(coordinator.shutdownTimeout()).isEqualTo(Duration.ofMillis(3000));
        assertThat(cancel.shutdownTimeout()).isEqualTo(Duration.ofMillis(1500));

        // S13/Rev 2 기본값: 일반 Brain requestTimeout = 25s
        BrainClientProperties brainProps = new Binder(new MapConfigurationPropertySource(Map.of(
                "proovy.brain.base-url", "https://proovy-brain.example",
                "proovy.brain.auth.mode", "id-token",
                "proovy.brain.auth.audience", "https://proovy-brain.example")))
                .bindOrCreate("proovy.brain", BrainClientProperties.class);
        assertThat(brainProps.requestTimeout()).isEqualTo(Duration.ofSeconds(25));
        assertThat(brainProps.firstStatusTimeout()).isEqualTo(Duration.ofSeconds(45));
        assertThat(brainProps.streamFirstFrameTimeout()).isEqualTo(Duration.ofSeconds(45));
        assertThat(brainProps.streamIdleTimeout()).isEqualTo(Duration.ofSeconds(30));

        new ApplicationContextRunner(() -> {
            AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
            StandardEnvironment env = new StandardEnvironment();
            env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            ctx.setEnvironment(env);
            return ctx;
        })
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("spring.profiles.active=prod")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    var env = ctx.getEnvironment();
                    assertThat(env.getProperty("server.shutdown")).isEqualTo("graceful");
                    assertThat(env.getProperty("spring.datasource.hikari.minimum-idle", Integer.class)).isEqualTo(1);
                    assertThat(env.getProperty("spring.datasource.hikari.maximum-pool-size", Integer.class)).isEqualTo(5);
                    assertThat(env.getProperty("spring.datasource.hikari.connection-timeout", Long.class))
                            .isEqualTo(1500L);
                    assertThat(env.getProperty("spring.datasource.hikari.validation-timeout", Long.class))
                            .isEqualTo(1000L);
                    assertThat(env.getProperty("spring.datasource.hikari.data-source-properties.connectTimeout",
                            Integer.class)).isEqualTo(2);
                    assertThat(env.getProperty("spring.datasource.hikari.data-source-properties.socketTimeout",
                            Integer.class)).isEqualTo(5);
                    assertThat(env.getProperty("spring.datasource.hikari.data-source-properties.cancelSignalTimeout",
                            Integer.class)).isEqualTo(1);
                    assertThat(env.getProperty("spring.data.redis.lettuce.pool.min-idle", Integer.class)).isEqualTo(0);
                    assertThat(env.getProperty("spring.task.execution.shutdown.await-termination", Boolean.class))
                            .isTrue();

                    Binder binder = Binder.get(env);
                    Duration webPhase = binder.bind("spring.lifecycle.timeout-per-shutdown-phase", Duration.class)
                            .orElse(null);
                    Duration asyncAwait = binder.bind("spring.task.execution.shutdown.await-termination-period",
                            Duration.class).orElse(null);
                    Duration redisTimeout = binder.bind("spring.data.redis.timeout", Duration.class).orElse(null);
                    Duration lettuceShutdown = binder.bind("spring.data.redis.lettuce.shutdown-timeout", Duration.class)
                            .orElse(null);
                    Duration redisPoolWait = binder.bind("spring.data.redis.lettuce.pool.max-wait", Duration.class)
                            .orElse(null);
                    assertThat(webPhase).isNotNull().isPositive();
                    assertThat(asyncAwait).isNotNull().isPositive();
                    assertThat(redisTimeout).isEqualTo(Duration.ofMillis(1500));
                    assertThat(lettuceShutdown).isEqualTo(Duration.ofMillis(500));
                    assertThat(redisPoolWait).isEqualTo(Duration.ofMillis(1000));

                    Duration totalBudget = webPhase.plus(coordinator.shutdownTimeout())
                            .plus(cancel.shutdownTimeout())
                            .plus(asyncAwait);
                    // S13/Rev 2: Cloud Run 10초 SIGTERM→SIGKILL 유예 안에서 Server 단계 합계 <= 8.5s (+ pool close <= 1.5s)
                    assertThat(totalBudget).isLessThanOrEqualTo(Duration.ofMillis(8500));
                    assertThat(totalBudget.plus(lettuceShutdown)).isLessThanOrEqualTo(Duration.ofSeconds(9));

                    // 실제 LettuceConnectionFactory close가 설정된 shutdown-timeout 예산 안에서 끝나는지 확인한다.
                    LettuceClientConfiguration lettuceConfig = LettuceClientConfiguration.builder()
                            .commandTimeout(redisTimeout)
                            .shutdownTimeout(lettuceShutdown)
                            .build();
                    LettuceConnectionFactory redisFactory = new LettuceConnectionFactory(
                            new RedisStandaloneConfiguration("127.0.0.1", 1), lettuceConfig);
                    redisFactory.setValidateConnection(false);
                    redisFactory.afterPropertiesSet();
                    long closeStarted = System.nanoTime();
                    redisFactory.destroy();
                    assertThat(Duration.ofNanos(System.nanoTime() - closeStarted))
                            .isLessThan(Duration.ofMillis(1_500));
                });
    }

    private static RunCoordinatorProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("proovy.run.coordinator", RunCoordinatorProperties.class);
    }
}
