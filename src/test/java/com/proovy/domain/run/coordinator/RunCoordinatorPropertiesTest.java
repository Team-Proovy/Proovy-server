package com.proovy.domain.run.coordinator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.proovy.domain.run.cancel.RunCancelFinalizer;
import com.proovy.domain.run.cancel.RunCancelProperties;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.StandardEnvironment;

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
    void gracefulShutdownPhasesAndBudgetsFitInsideCloudRun10SecondGrace() {
        RunCoordinatorProperties coordinator = bind(Map.of());
        RunCancelProperties cancel = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("proovy.run.cancel", RunCancelProperties.class);

        // 종료 순서는 높은 phase부터: Tomcat graceful(-1024) → Tomcat stop(-2048) → RunCoordinator(-3072) → RunCancelFinalizer(-4096)
        assertThat(RunCoordinator.LIFECYCLE_PHASE).isLessThan(SmartLifecycle.DEFAULT_PHASE - 2048);
        assertThat(RunCoordinator.LIFECYCLE_PHASE).isGreaterThan(RunCancelFinalizer.LIFECYCLE_PHASE);
        assertThat(coordinator.shutdownTimeout()).isEqualTo(Duration.ofMillis(3500));
        assertThat(cancel.shutdownTimeout()).isEqualTo(Duration.ofMillis(1500));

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
                    assertThat(env.getProperty("spring.data.redis.lettuce.pool.min-idle", Integer.class)).isEqualTo(0);
                    assertThat(env.getProperty("spring.task.execution.shutdown.await-termination", Boolean.class))
                            .isTrue();

                    Binder binder = Binder.get(env);
                    Duration webPhase = binder.bind("spring.lifecycle.timeout-per-shutdown-phase", Duration.class)
                            .orElse(null);
                    Duration asyncAwait = binder.bind("spring.task.execution.shutdown.await-termination-period",
                            Duration.class).orElse(null);
                    assertThat(webPhase).isNotNull().isPositive();
                    assertThat(asyncAwait).isNotNull().isPositive();

                    Duration totalBudget = webPhase.plus(coordinator.shutdownTimeout())
                            .plus(cancel.shutdownTimeout())
                            .plus(asyncAwait);
                    // Cloud Run 10초 SIGTERM→SIGKILL 유예 안에서 DB/Redis pool 정리 여유(>=1s)까지 남긴다
                    assertThat(totalBudget).isLessThanOrEqualTo(Duration.ofSeconds(9));
                });
    }

    private static RunCoordinatorProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("proovy.run.coordinator", RunCoordinatorProperties.class);
    }
}
