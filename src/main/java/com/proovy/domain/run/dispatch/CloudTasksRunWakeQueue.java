package com.proovy.domain.run.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import io.netty.channel.ChannelOption;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;

/**
 * Cloud Tasks REST API v2 ({@code POST /v2/{parent}/tasks}, {@code GET /v2/{name}}) 직접 클라이언트.
 * 추가 외부 의존성 없이 기존 {@code google-auth-library-oauth2-http}와 {@link WebClient}만 사용한다.
 */
@Slf4j
public class CloudTasksRunWakeQueue implements RunWakeQueue {

    private static final String CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform";

    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final String queuePath;
    private final URI workerTargetUrl;
    private final String workerAudience;
    private final String serviceAccountEmail;
    private final Duration requestTimeout;
    private final Duration dispatchDeadline;
    private final Supplier<String> accessTokenSupplier;
    private final Clock clock;

    public CloudTasksRunWakeQueue(
            URI apiBaseUrl,
            String queuePath,
            URI workerTargetUrl,
            String workerAudience,
            String serviceAccountEmail,
            Duration requestTimeout,
            Duration dispatchDeadline,
            ObjectMapper objectMapper,
            Supplier<String> accessTokenSupplier,
            Clock clock) {
        this.queuePath = stripLeadingSlash(queuePath);
        this.workerTargetUrl = workerTargetUrl;
        this.workerAudience = workerAudience;
        this.serviceAccountEmail = serviceAccountEmail;
        this.requestTimeout = requestTimeout;
        this.dispatchDeadline = dispatchDeadline;
        this.objectMapper = objectMapper;
        this.accessTokenSupplier = accessTokenSupplier;
        this.clock = clock;
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(Math.min(requestTimeout.toMillis(), 5_000L)))
                .followRedirect(false);
        this.webClient = WebClient.builder()
                .baseUrl(apiBaseUrl.toString())
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    public static Supplier<String> applicationDefaultAccessToken() {
        return () -> {
            try {
                GoogleCredentials credentials = GoogleCredentials.getApplicationDefault()
                        .createScoped(List.of(CLOUD_PLATFORM_SCOPE));
                credentials.refreshIfExpired();
                AccessToken token = credentials.getAccessToken();
                if (token == null || token.getTokenValue() == null || token.getTokenValue().isBlank()) {
                    throw new IllegalStateException("Cloud Tasks access token is empty");
                }
                return token.getTokenValue();
            } catch (IOException e) {
                throw new IllegalStateException("Cloud Tasks credentials unavailable");
            }
        };
    }

    @Override
    public CreateOutcome createDelayedTask(String taskName, RunWakePayload payload, Duration delay) {
        String token;
        try {
            token = fetchAccessToken();
        } catch (RuntimeException e) {
            log.warn("cloud tasks access token unavailable: cause={}", e.getClass().getSimpleName());
            return CreateOutcome.UNAVAILABLE;
        }
        ObjectNode body = buildCreateBody(taskName, payload, delay);
        try {
            Integer status = webClient.post()
                    .uri("/v2/" + queuePath + "/tasks")
                    .headers(headers -> {
                        headers.setBearerAuth(token);
                        headers.setContentType(MediaType.APPLICATION_JSON);
                    })
                    .bodyValue(body)
                    .exchangeToMono(response -> response.releaseBody().thenReturn(response.statusCode().value()))
                    .timeout(requestTimeout)
                    .block();
            if (status == null) {
                return CreateOutcome.AMBIGUOUS;
            }
            if (status >= 200 && status < 300) {
                return CreateOutcome.CREATED;
            }
            if (status == 409) {
                return CreateOutcome.ALREADY_EXISTS;
            }
            if (status == 401 || status == 403 || status == 400 || status == 404) {
                log.warn("cloud tasks createTask rejected: httpStatus={}", status);
                return CreateOutcome.UNAVAILABLE;
            }
            log.warn("cloud tasks createTask ambiguous status: httpStatus={}", status);
            return CreateOutcome.AMBIGUOUS;
        } catch (RuntimeException e) {
            log.warn("cloud tasks createTask failed ambiguously: cause={}", e.getClass().getSimpleName());
            return CreateOutcome.AMBIGUOUS;
        }
    }

    @Override
    public GetOutcome getTask(String taskName) {
        String token;
        try {
            token = fetchAccessToken();
        } catch (RuntimeException e) {
            log.warn("cloud tasks getTask token unavailable: cause={}", e.getClass().getSimpleName());
            return GetOutcome.UNRESOLVED;
        }
        String normalized = stripLeadingSlash(taskName);
        try {
            return webClient.get()
                    .uri("/v2/" + normalized)
                    .headers(headers -> headers.setBearerAuth(token))
                    .exchangeToMono(response -> {
                        int status = response.statusCode().value();
                        if (status == 200) {
                            return response.bodyToMono(String.class)
                                    .map(json -> matchesExactTaskName(json, normalized)
                                            ? GetOutcome.LIVE : GetOutcome.UNRESOLVED)
                                    .defaultIfEmpty(GetOutcome.UNRESOLVED);
                        }
                        if (status == 404) {
                            return response.releaseBody().thenReturn(GetOutcome.NOT_FOUND);
                        }
                        return response.releaseBody().thenReturn(GetOutcome.UNRESOLVED);
                    })
                    .timeout(requestTimeout)
                    .onErrorReturn(GetOutcome.UNRESOLVED)
                    .block();
        } catch (RuntimeException e) {
            log.warn("cloud tasks getTask failed: cause={}", e.getClass().getSimpleName());
            return GetOutcome.UNRESOLVED;
        }
    }

    private String fetchAccessToken() {
        return Mono.fromCallable(accessTokenSupplier::get)
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(requestTimeout)
                .block();
    }

    private ObjectNode buildCreateBody(String taskName, RunWakePayload payload, Duration delay) {
        try {
            byte[] payloadBytes = objectMapper.writeValueAsBytes(payload);
            String base64Body = Base64.getEncoder().encodeToString(payloadBytes);
            Instant scheduleTime = clock.instant().plus(delay);

            ObjectNode oidc = objectMapper.createObjectNode();
            oidc.put("serviceAccountEmail", serviceAccountEmail);
            oidc.put("audience", workerAudience);

            ObjectNode headers = objectMapper.createObjectNode();
            headers.put("Content-Type", MediaType.APPLICATION_JSON_VALUE);

            ObjectNode httpRequest = objectMapper.createObjectNode();
            httpRequest.put("httpMethod", "POST");
            httpRequest.put("url", resolveOperationUrl(payload.operation()));
            httpRequest.set("headers", headers);
            httpRequest.put("body", base64Body);
            httpRequest.set("oidcToken", oidc);

            ObjectNode task = objectMapper.createObjectNode();
            task.put("name", stripLeadingSlash(taskName));
            task.put("scheduleTime", scheduleTime.toString());
            task.put("dispatchDeadline", dispatchDeadline.toSeconds() + "s");
            task.set("httpRequest", httpRequest);

            ObjectNode root = objectMapper.createObjectNode();
            root.set("task", task);
            return root;
        } catch (IOException e) {
            throw new IllegalStateException("failed to serialize wake payload", e);
        }
    }

    private String resolveOperationUrl(RunWakeOperation operation) {
        String raw = workerTargetUrl.toString();
        if (raw.endsWith("/internal/v1/worker/wakes")
                || raw.endsWith("/internal/v1/worker/runs/execute")
                || raw.endsWith("/internal/v1/worker/runs/cancel-finalize")) {
            return raw;
        }
        String base = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
        return base + operation.workerPath();
    }

    private boolean matchesExactTaskName(String json, String expectedName) {
        try {
            JsonNode tree = objectMapper.readTree(json);
            JsonNode name = tree.get("name");
            return name != null && name.isTextual() && expectedName.equals(stripLeadingSlash(name.asText()));
        } catch (IOException e) {
            return false;
        }
    }

    private static String stripLeadingSlash(String path) {
        return path != null && path.startsWith("/") ? path.substring(1) : path;
    }
}
