package com.proovy.domain.run.dispatch;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proovy.domain.run.dispatch.RunDispatchProperties.DispatchMode;
import com.proovy.domain.run.dispatch.RunDispatchProperties.WorkerAuthMode;
import java.net.URI;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * {@code proovy.run.dispatch.*} 구성 및 운영 fail-closed 기동 검증(task 2.38).
 * {@code cloud-tasks} 모드에서 큐 경로·허용 SA·대상 URL/audience가 누락되거나
 * prod 프로파일에서 OIDC가 아닌 인증 모드를 쓰면 기동을 즉시 차단한다.
 */
@Configuration
@EnableConfigurationProperties(RunDispatchProperties.class)
public class RunDispatchConfig {

    private static final String WORKER_WAKE_PATH = "/internal/v1/worker/wakes";

    @Bean
    @ConditionalOnMissingBean(RunWakeQueue.class)
    public RunWakeQueue runWakeQueue(
            RunDispatchProperties properties,
            @Value("${proovy.api.public-base-url:}") String publicBaseUrl,
            ObjectMapper objectMapper,
            Environment environment) {
        if (properties.mode() != DispatchMode.CLOUD_TASKS) {
            return new DisabledRunWakeQueue();
        }
        ResolvedTargets targets = validateCloudTasksConfig(properties, publicBaseUrl, environment);
        return new CloudTasksRunWakeQueue(
                properties.apiBaseUrl(),
                properties.queuePath(),
                targets.workerTargetUrl(),
                targets.workerAudience(),
                properties.allowedServiceAccountEmail(),
                properties.queueRequestTimeout(),
                properties.taskDispatchDeadline(),
                objectMapper,
                CloudTasksRunWakeQueue.applicationDefaultAccessToken(),
                Clock.systemUTC());
    }

    @Bean(name = "internalOidcTokenVerifier")
    @ConditionalOnMissingBean(name = "internalOidcTokenVerifier")
    @ConditionalOnProperty(prefix = "proovy.run.dispatch", name = "mode", havingValue = "cloud-tasks")
    public InternalOidcTokenVerifier internalOidcTokenVerifier(
            RunDispatchProperties properties,
            @Value("${proovy.api.public-base-url:}") String publicBaseUrl,
            Environment environment) {
        ResolvedTargets targets = validateCloudTasksConfig(properties, publicBaseUrl, environment);
        return switch (properties.authMode()) {
            case OIDC -> new GoogleInternalOidcTokenVerifier(
                    targets.workerAudience(), properties.allowedServiceAccountEmail());
            case SHARED_TOKEN -> new SharedTokenInternalVerifier(
                    properties.sharedToken(), properties.allowedServiceAccountEmail());
        };
    }

    /**
     * {@code /internal/v1/worker/runs/repair} 전용 별도 운영자 인증 검증기(P1#5).
     * 별도 {@code repair-allowed-service-account-email}(또는 로컬/테스트 전용 {@code repair-shared-token})이
     * 설정되지 않으면 빈을 등록하지 않아 repair 경로는 fail-closed(403)로 비활성화된다.
     */
    @Bean(name = "internalRepairOidcTokenVerifier")
    @ConditionalOnMissingBean(name = "internalRepairOidcTokenVerifier")
    @ConditionalOnProperty(prefix = "proovy.run.dispatch", name = "mode", havingValue = "cloud-tasks")
    public InternalOidcTokenVerifier internalRepairOidcTokenVerifier(
            RunDispatchProperties properties,
            @Value("${proovy.api.public-base-url:}") String publicBaseUrl,
            Environment environment) {
        ResolvedTargets targets = validateCloudTasksConfig(properties, publicBaseUrl, environment);
        String repairSa = properties.repairAllowedServiceAccountEmail();
        if (repairSa == null || repairSa.isBlank()) {
            return null;
        }
        return switch (properties.authMode()) {
            case OIDC -> new GoogleInternalOidcTokenVerifier(targets.workerAudience(), repairSa);
            case SHARED_TOKEN -> {
                if (properties.repairSharedToken() == null || properties.repairSharedToken().isBlank()) {
                    throw new IllegalStateException(
                            "proovy.run.dispatch.repair-shared-token is required when repair SA is configured in shared-token mode");
                }
                yield new SharedTokenInternalVerifier(properties.repairSharedToken(), repairSa);
            }
        };
    }

    static ResolvedTargets validateCloudTasksConfig(
            RunDispatchProperties properties, String publicBaseUrl, Environment environment) {
        boolean prod = environment.acceptsProfiles(Profiles.of("prod"));
        boolean maintenanceJob = environment.acceptsProfiles(Profiles.of("maintenance-job"));
        // cloud-tasks 모드에서 coordinator가 꺼져 있으면 과금은 성공하지만 워커가 실행할 수 없다 — 기동 시 차단한다.
        String coordinatorEnabled = environment.getProperty("proovy.run.coordinator.enabled");
        if (!maintenanceJob && "false".equalsIgnoreCase(coordinatorEnabled)) {
            throw new IllegalStateException(
                    "proovy.run.dispatch.mode=cloud-tasks requires proovy.run.coordinator.enabled=true");
        }
        if (prod && properties.authMode() != WorkerAuthMode.OIDC) {
            throw new IllegalStateException(
                    "prod profile requires proovy.run.dispatch.auth-mode=oidc for cloud-tasks dispatch");
        }
        if (properties.queuePath() == null || !properties.queuePath().matches(
                "^projects/[^/]+/locations/[^/]+/queues/[^/]+$")) {
            throw new IllegalStateException(
                    "proovy.run.dispatch.queue-path must match projects/{project}/locations/{region}/queues/{queue}");
        }
        if (properties.allowedServiceAccountEmail() == null || properties.allowedServiceAccountEmail().isBlank()) {
            throw new IllegalStateException(
                    "proovy.run.dispatch.allowed-service-account-email is required in cloud-tasks mode");
        }
        if (properties.repairAllowedServiceAccountEmail() != null
                && !properties.repairAllowedServiceAccountEmail().isBlank()
                && properties.repairAllowedServiceAccountEmail().trim()
                        .equalsIgnoreCase(properties.allowedServiceAccountEmail().trim())) {
            throw new IllegalStateException(
                    "proovy.run.dispatch.repair-allowed-service-account-email must be distinct from allowed-service-account-email");
        }
        URI targetUrl = resolveTargetUrl(properties.workerTargetUrl(), publicBaseUrl);
        String audience = resolveAudience(properties.workerAudience(), publicBaseUrl);
        if (targetUrl == null) {
            throw new IllegalStateException(
                    "proovy.run.dispatch.worker-target-url or proovy.api.public-base-url is required in cloud-tasks mode");
        }
        if (audience == null || audience.isBlank()) {
            throw new IllegalStateException(
                    "proovy.run.dispatch.worker-audience or proovy.api.public-base-url is required in cloud-tasks mode");
        }
        if (prod && (!"https".equals(targetUrl.getScheme()) || !audience.startsWith("https://"))) {
            throw new IllegalStateException(
                    "prod profile requires https worker-target-url and worker-audience in cloud-tasks mode");
        }
        return new ResolvedTargets(targetUrl, audience);
    }

    private static URI resolveTargetUrl(URI explicit, String publicBaseUrl) {
        if (explicit != null) {
            return explicit;
        }
        if (publicBaseUrl == null || publicBaseUrl.isBlank()) {
            return null;
        }
        String base = publicBaseUrl.endsWith("/")
                ? publicBaseUrl.substring(0, publicBaseUrl.length() - 1) : publicBaseUrl;
        return URI.create(base);
    }

    private static String resolveAudience(String explicit, String publicBaseUrl) {
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        if (publicBaseUrl == null || publicBaseUrl.isBlank()) {
            return null;
        }
        return publicBaseUrl.endsWith("/")
                ? publicBaseUrl.substring(0, publicBaseUrl.length() - 1) : publicBaseUrl;
    }

    record ResolvedTargets(URI workerTargetUrl, String workerAudience) {
    }

    private static final class DisabledRunWakeQueue implements RunWakeQueue {
        @Override
        public CreateOutcome createDelayedTask(String taskName, RunWakePayload payload, java.time.Duration delay) {
            throw new IllegalStateException("RunWakeQueue is disabled in local-poll mode");
        }

        @Override
        public GetOutcome getTask(String taskName) {
            throw new IllegalStateException("RunWakeQueue is disabled in local-poll mode");
        }
    }
}
