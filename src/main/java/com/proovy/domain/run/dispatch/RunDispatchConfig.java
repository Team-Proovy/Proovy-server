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

    @Bean
    @ConditionalOnMissingBean(InternalOidcTokenVerifier.class)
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

    static ResolvedTargets validateCloudTasksConfig(
            RunDispatchProperties properties, String publicBaseUrl, Environment environment) {
        boolean prod = environment.acceptsProfiles(Profiles.of("prod"));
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
        return URI.create(base + WORKER_WAKE_PATH);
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
