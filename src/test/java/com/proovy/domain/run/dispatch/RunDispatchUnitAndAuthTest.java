package com.proovy.domain.run.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Task 2.38 단위·전송·인증 테스트:
 * <ul>
 *   <li>Google OIDC RS256 서명·iss·exp·aud·email·email_verified 실제 검증(오프라인 RSA 키쌍)</li>
 *   <li>prod 프로파일 cloud-tasks fail-closed 기동 설정 검증</li>
 *   <li>CloudTasksRunWakeQueue의 불투명 payload(사용자 콘텐츠 없음)·409/404/5xx/getTask 분류 검증</li>
 * </ul>
 */
class RunDispatchUnitAndAuthTest {

    private static final String AUDIENCE = "https://proovy-server-api.asia-northeast3.run.app";
    private static final String ALLOWED_SA = "proovy-tasks-sa@proovy-staging.iam.gserviceaccount.com";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("GoogleInternalOidcTokenVerifier는 실제 RS256 서명·iss·aud·email·email_verified·exp를 fail-closed 검증한다")
    void googleOidcVerifierValidatesSignatureAndAllClaims() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair validKeys = kpg.generateKeyPair();
        KeyPair otherKeys = kpg.generateKeyPair();

        Instant now = Instant.parse("2026-11-27T12:00:00Z");
        com.google.api.client.util.Clock fixedClock = () -> now.toEpochMilli();
        GoogleInternalOidcTokenVerifier verifier = new GoogleInternalOidcTokenVerifier(
                AUDIENCE, ALLOWED_SA, validKeys.getPublic(), fixedClock);

        // 유효한 Google OIDC RS256 ID 토큰 (Google OIDC는 문자열 aud를 발급한다)
        String validToken = Jwts.builder()
                .issuer("https://accounts.google.com")
                .claim("aud", AUDIENCE)
                .subject("10987654321")
                .claim("email", ALLOWED_SA)
                .claim("email_verified", true)
                .issuedAt(Date.from(now.minusSeconds(60)))
                .expiration(Date.from(now.plusSeconds(300)))
                .signWith(validKeys.getPrivate(), Jwts.SIG.RS256)
                .compact();
        assertThat(verifier.verify(validToken).email()).isEqualTo(ALLOWED_SA);

        // 잘못된 audience → 거부
        String wrongAud = Jwts.builder()
                .issuer("https://accounts.google.com")
                .claim("aud", "https://evil.example")
                .claim("email", ALLOWED_SA)
                .claim("email_verified", true)
                .expiration(Date.from(now.plusSeconds(300)))
                .signWith(validKeys.getPrivate(), Jwts.SIG.RS256)
                .compact();
        assertThatThrownBy(() -> verifier.verify(wrongAud))
                .isInstanceOf(InternalOidcTokenVerifier.VerificationException.class);

        // 허용되지 않은 SA → 거부
        String wrongSa = Jwts.builder()
                .issuer("https://accounts.google.com")
                .claim("aud", AUDIENCE)
                .claim("email", "other-sa@proovy-staging.iam.gserviceaccount.com")
                .claim("email_verified", true)
                .expiration(Date.from(now.plusSeconds(300)))
                .signWith(validKeys.getPrivate(), Jwts.SIG.RS256)
                .compact();
        assertThatThrownBy(() -> verifier.verify(wrongSa))
                .isInstanceOf(InternalOidcTokenVerifier.VerificationException.class);

        // email_verified=false → 거부
        String unverified = Jwts.builder()
                .issuer("https://accounts.google.com")
                .claim("aud", AUDIENCE)
                .claim("email", ALLOWED_SA)
                .claim("email_verified", false)
                .expiration(Date.from(now.plusSeconds(300)))
                .signWith(validKeys.getPrivate(), Jwts.SIG.RS256)
                .compact();
        assertThatThrownBy(() -> verifier.verify(unverified))
                .isInstanceOf(InternalOidcTokenVerifier.VerificationException.class);

        // 신뢰하지 않는 issuer → 거부
        String wrongIssuer = Jwts.builder()
                .issuer("https://attacker.example")
                .claim("aud", AUDIENCE)
                .claim("email", ALLOWED_SA)
                .claim("email_verified", true)
                .expiration(Date.from(now.plusSeconds(300)))
                .signWith(validKeys.getPrivate(), Jwts.SIG.RS256)
                .compact();
        assertThatThrownBy(() -> verifier.verify(wrongIssuer))
                .isInstanceOf(InternalOidcTokenVerifier.VerificationException.class);

        // 만료된 토큰 → 거부
        String expired = Jwts.builder()
                .issuer("https://accounts.google.com")
                .claim("aud", AUDIENCE)
                .claim("email", ALLOWED_SA)
                .claim("email_verified", true)
                .expiration(Date.from(now.minusSeconds(600)))
                .signWith(validKeys.getPrivate(), Jwts.SIG.RS256)
                .compact();
        assertThatThrownBy(() -> verifier.verify(expired))
                .isInstanceOf(InternalOidcTokenVerifier.VerificationException.class);

        // 다른 RSA 키 서명 → 거부
        String forgedRsa = Jwts.builder()
                .issuer("https://accounts.google.com")
                .claim("aud", AUDIENCE)
                .claim("email", ALLOWED_SA)
                .claim("email_verified", true)
                .expiration(Date.from(now.plusSeconds(300)))
                .signWith(otherKeys.getPrivate(), Jwts.SIG.RS256)
                .compact();
        assertThatThrownBy(() -> verifier.verify(forgedRsa))
                .isInstanceOf(InternalOidcTokenVerifier.VerificationException.class);

        // 사용자 HS256 JWT → 거부
        String userHs256Jwt = Jwts.builder()
                .subject("42")
                .expiration(Date.from(now.plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor("test-jwt-secret-test-jwt-secret-0123456789".getBytes(StandardCharsets.UTF_8)))
                .compact();
        assertThatThrownBy(() -> verifier.verify(userHs256Jwt))
                .isInstanceOf(InternalOidcTokenVerifier.VerificationException.class);
    }

    @Configuration
    static class ObjectMapperConfig {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    @Test
    @DisplayName("prod profile의 cloud-tasks 모드는 OIDC·https URL·큐 경로·허용 SA 누락 시 기동을 fail-closed 차단한다")
    void prodCloudTasksConfigFailsClosedOnMissingOrInsecureSettings() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(ObjectMapperConfig.class, RunDispatchConfig.class);

        // local-poll 기본은 Cloud Tasks 설정 없이 정상 기동
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(RunWakeQueue.class);
            assertThat(ctx).doesNotHaveBean(InternalOidcTokenVerifier.class);
        });

        // prod + cloud-tasks + shared-token 거부
        runner.withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("prod"))
                .withPropertyValues(
                        "proovy.run.dispatch.mode=cloud-tasks",
                        "proovy.run.dispatch.auth-mode=shared-token",
                        "proovy.run.dispatch.shared-token=secret",
                        "proovy.run.dispatch.queue-path=projects/p/locations/asia-northeast3/queues/q",
                        "proovy.run.dispatch.allowed-service-account-email=" + ALLOWED_SA,
                        "proovy.api.public-base-url=" + AUDIENCE)
                .run(ctx -> assertThat(ctx).hasFailed());

        // prod + cloud-tasks + http URL 거부
        runner.withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("prod"))
                .withPropertyValues(
                        "proovy.run.dispatch.mode=cloud-tasks",
                        "proovy.run.dispatch.auth-mode=oidc",
                        "proovy.run.dispatch.queue-path=projects/p/locations/asia-northeast3/queues/q",
                        "proovy.run.dispatch.allowed-service-account-email=" + ALLOWED_SA,
                        "proovy.api.public-base-url=http://insecure.example")
                .run(ctx -> assertThat(ctx).hasFailed());

        // prod + cloud-tasks + 잘못된 queuePath 거부
        runner.withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("prod"))
                .withPropertyValues(
                        "proovy.run.dispatch.mode=cloud-tasks",
                        "proovy.run.dispatch.auth-mode=oidc",
                        "proovy.run.dispatch.queue-path=bad-queue",
                        "proovy.run.dispatch.allowed-service-account-email=" + ALLOWED_SA,
                        "proovy.api.public-base-url=" + AUDIENCE)
                .run(ctx -> assertThat(ctx).hasFailed());

        // prod + cloud-tasks + coordinator.enabled=false 조합 거부(P2)
        runner.withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("prod"))
                .withPropertyValues(
                        "proovy.run.coordinator.enabled=false",
                        "proovy.run.dispatch.mode=cloud-tasks",
                        "proovy.run.dispatch.auth-mode=oidc",
                        "proovy.run.dispatch.queue-path=projects/p/locations/asia-northeast3/queues/q",
                        "proovy.run.dispatch.allowed-service-account-email=" + ALLOWED_SA,
                        "proovy.api.public-base-url=" + AUDIENCE)
                .run(ctx -> assertThat(ctx).hasFailed());

        // prod + cloud-tasks + repair SA가 worker SA와 동일하면 거부(P1#5)
        runner.withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("prod"))
                .withPropertyValues(
                        "proovy.run.dispatch.mode=cloud-tasks",
                        "proovy.run.dispatch.auth-mode=oidc",
                        "proovy.run.dispatch.queue-path=projects/p/locations/asia-northeast3/queues/q",
                        "proovy.run.dispatch.allowed-service-account-email=" + ALLOWED_SA,
                        "proovy.run.dispatch.repair-allowed-service-account-email=" + ALLOWED_SA,
                        "proovy.api.public-base-url=" + AUDIENCE)
                .run(ctx -> assertThat(ctx).hasFailed());

        // prod + cloud-tasks + 완전한 https + OIDC 설정은 정상 기동(repair 미설정 시 repair verifier 비활성)
        runner.withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("prod"))
                .withPropertyValues(
                        "proovy.run.dispatch.mode=cloud-tasks",
                        "proovy.run.dispatch.auth-mode=oidc",
                        "proovy.run.dispatch.queue-path=projects/p/locations/asia-northeast3/queues/q",
                        "proovy.run.dispatch.allowed-service-account-email=" + ALLOWED_SA,
                        "proovy.api.public-base-url=" + AUDIENCE)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean("internalOidcTokenVerifier"))
                            .isInstanceOf(GoogleInternalOidcTokenVerifier.class);
                    assertThat(ctx.getBean("internalRepairOidcTokenVerifier").toString()).isEqualTo("null");
                });

        // prod + cloud-tasks + 별도 repair SA 설정 시 별도 repair OIDC 검증기 생성
        runner.withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("prod"))
                .withPropertyValues(
                        "proovy.run.dispatch.mode=cloud-tasks",
                        "proovy.run.dispatch.auth-mode=oidc",
                        "proovy.run.dispatch.queue-path=projects/p/locations/asia-northeast3/queues/q",
                        "proovy.run.dispatch.allowed-service-account-email=" + ALLOWED_SA,
                        "proovy.run.dispatch.repair-allowed-service-account-email=proovy-repair-sa@proovy-staging.iam.gserviceaccount.com",
                        "proovy.api.public-base-url=" + AUDIENCE)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean("internalRepairOidcTokenVerifier"))
                            .isInstanceOf(GoogleInternalOidcTokenVerifier.class);
                });
    }

    @Test
    @DisplayName("CloudTasksRunWakeQueue는 불투명 payload와 OIDC 타깃만 전송하고 200·409·404·503 응답을 정확히 분류한다")
    void cloudTasksClientSendsOpaquePayloadAndClassifiesOutcomes() throws Exception {
        List<String> receivedBodies = new CopyOnWriteArrayList<>();
        AtomicReference<Integer> nextPostStatus = new AtomicReference<>(200);
        AtomicReference<Integer> nextGetStatus = new AtomicReference<>(200);
        AtomicReference<String> nextGetBody = new AtomicReference<>("{}");

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", (HttpExchange exchange) -> {
            try {
                if ("POST".equals(exchange.getRequestMethod())) {
                    receivedBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    int status = nextPostStatus.get();
                    byte[] resp = "{\"name\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(status, resp.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(resp);
                    }
                } else {
                    int status = nextGetStatus.get();
                    byte[] resp = nextGetBody.get().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(status, resp.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(resp);
                    }
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String queuePath = "projects/proovy-staging/locations/asia-northeast3/queues/proovy-run-wake";
            UUID reservationId = UUID.randomUUID();
            UUID runId = UUID.randomUUID();
            String taskName = RunDispatchReservationStore.taskName(queuePath, RunWakeOperation.ADMIT_RUN,
                    reservationId, 1);
            Clock fixed = Clock.fixed(Instant.parse("2026-11-27T12:00:00Z"), ZoneOffset.UTC);

            CloudTasksRunWakeQueue client = new CloudTasksRunWakeQueue(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    queuePath,
                    URI.create(AUDIENCE + "/internal/v1/worker/wakes"),
                    AUDIENCE,
                    ALLOWED_SA,
                    Duration.ofSeconds(10),
                    Duration.ofSeconds(300),
                    JSON,
                    () -> "gcp-access-token",
                    fixed);

            RunWakePayload payload = new RunWakePayload(reservationId, runId, RunWakeOperation.ADMIT_RUN, 1);
            assertThat(client.createDelayedTask(taskName, payload, Duration.ofSeconds(2)))
                    .isEqualTo(RunWakeQueue.CreateOutcome.CREATED);

            JsonNode sent = JSON.readTree(receivedBodies.get(0));
            assertThat(sent.at("/task/name").asText()).isEqualTo(taskName);
            assertThat(sent.at("/task/scheduleTime").asText()).isEqualTo("2026-11-27T12:00:02Z");
            assertThat(sent.at("/task/dispatchDeadline").asText()).isEqualTo("300s");
            assertThat(sent.at("/task/httpRequest/url").asText()).isEqualTo(AUDIENCE + "/internal/v1/worker/wakes");
            assertThat(sent.at("/task/httpRequest/oidcToken/serviceAccountEmail").asText()).isEqualTo(ALLOWED_SA);
            assertThat(sent.at("/task/httpRequest/oidcToken/audience").asText()).isEqualTo(AUDIENCE);

            String decodedBody = new String(
                    Base64.getDecoder().decode(sent.at("/task/httpRequest/body").asText()), StandardCharsets.UTF_8);
            JsonNode payloadNode = JSON.readTree(decodedBody);
            assertThat(payloadNode.fieldNames()).toIterable()
                    .containsExactlyInAnyOrder("reservationId", "runId", "operation", "generation");
            assertThat(payloadNode.get("reservationId").asText()).isEqualTo(reservationId.toString());
            assertThat(payloadNode.get("runId").asText()).isEqualTo(runId.toString());
            assertThat(payloadNode.get("operation").asText()).isEqualTo("EXECUTE_RUN");
            assertThat(payloadNode.get("generation").asInt()).isEqualTo(1);

            // 구 별칭(admit_run/cancel_run) 역직렬화 하위 호환 검증
            RunWakePayload legacy = JSON.readValue(
                    "{\"reservationId\":\"" + reservationId + "\",\"operation\":\"admit_run\",\"generation\":2}",
                    RunWakePayload.class);
            assertThat(legacy.operation()).isEqualTo(RunWakeOperation.ADMIT_RUN);
            assertThat(legacy.runId()).isNull();

            nextPostStatus.set(409);
            assertThat(client.createDelayedTask(taskName, payload, Duration.ofSeconds(2)))
                    .isEqualTo(RunWakeQueue.CreateOutcome.ALREADY_EXISTS);
            nextPostStatus.set(503);
            assertThat(client.createDelayedTask(taskName, payload, Duration.ofSeconds(2)))
                    .isEqualTo(RunWakeQueue.CreateOutcome.AMBIGUOUS);
            nextPostStatus.set(403);
            assertThat(client.createDelayedTask(taskName, payload, Duration.ofSeconds(2)))
                    .isEqualTo(RunWakeQueue.CreateOutcome.UNAVAILABLE);

            nextGetStatus.set(200);
            nextGetBody.set("{\"name\":\"" + taskName + "\"}");
            assertThat(client.getTask(taskName)).isEqualTo(RunWakeQueue.GetOutcome.LIVE);

            nextGetStatus.set(404);
            nextGetBody.set("{\"error\":{\"code\":404}}");
            assertThat(client.getTask(taskName)).isEqualTo(RunWakeQueue.GetOutcome.NOT_FOUND);

            nextGetStatus.set(500);
            nextGetBody.set("{}");
            assertThat(client.getTask(taskName)).isEqualTo(RunWakeQueue.GetOutcome.UNRESOLVED);
        } finally {
            server.stop(0);
        }
    }
}
