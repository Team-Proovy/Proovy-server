package com.proovy.domain.run.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.proovy.domain.asset.service.StorageCleanupOutboxService;
import com.proovy.domain.auth.service.AccessTokenBlacklistService;
import com.proovy.domain.auth.service.JwtTokenProvider;
import com.proovy.domain.run.admission.RunAdmission;
import com.proovy.domain.run.admission.RunAdmissionRejectedException;
import com.proovy.domain.run.admission.RunAdmissionService;
import com.proovy.domain.run.admission.RunAdmissionTransaction;
import com.proovy.domain.run.brain.InternalRunRequest;
import com.proovy.domain.run.brain.InternalRunWire;
import com.proovy.domain.run.cancel.RunCancelFinalizer;
import com.proovy.domain.run.cancel.RunCancelService;
import com.proovy.domain.run.contract.BrowserRequestFingerprint;
import com.proovy.domain.run.contract.CancelOutcome;
import com.proovy.domain.run.contract.ConversationRunRequest;
import com.proovy.domain.run.contract.PublicRunStatus;
import com.proovy.domain.run.contract.RunCancelResult;
import com.proovy.domain.run.coordinator.RunClaimStore;
import com.proovy.domain.run.coordinator.RunCoordinator;
import com.proovy.domain.run.coordinator.RunCoordinatorProperties;
import com.proovy.domain.run.dispatch.RunDispatchReservationStore.ReservationFence;
import com.proovy.domain.run.dispatch.RunWakeQueue.CreateOutcome;
import com.proovy.domain.run.dispatch.RunWakeQueue.GetOutcome;
import com.proovy.domain.run.entity.RunFailureCode;
import com.proovy.domain.run.terminal.RunTerminalService;
import com.proovy.domain.run.terminal.TerminalSettlement;
import com.proovy.domain.usage.service.RequestUsageService;
import com.proovy.global.response.ErrorCode;
import com.proovy.support.db.PostgresTestDatabase;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Task 2.38 PostgreSQL + 실제 HTTP 통합 테스트 (cloud-tasks 사전 커밋 지연 wake 예약 설계).
 * <p>
 * 검증 범위:
 * <ul>
 *   <li>큐 장애·모호한 응답 미해소 시 차감·run 커밋 전 503 차단</li>
 *   <li>409 ALREADY_EXISTS + 404 tombstone 시 새 세대 발급 및 낡은 세대 무실행 200 ACK</li>
 *   <li>커밋 직후 프로세스 단절·브라우저 이탈(폴링 없음) 상태에서 사전 예약된 wake로 완료 수렴</li>
 *   <li>사전 커밋 고아 예약(OPEN window 중 503 재시도 → 만료 뒤 CLOSED 전환·200 ACK·늦은 커밋 롤백)</li>
 *   <li>동시 중복 워커 전달(live lease 503), stale lease takeover(RECOVER) 저장 terminal 회수</li>
 *   <li>불변 3분 deadline 만료 시 Brain 미호출 expireDeadline + 보상 후 200 ACK</li>
 *   <li>취소(PENDING 큐 0회, RUNNING 사전 CANCEL_RUN wake + CANCELING 중 원본 wake 책임 유지)</li>
 *   <li>내부 워커 인증 경계(무토큰 401, 사용자 JWT 403, 위조 토큰 403)</li>
 *   <li>비권한·충돌·잔액 부족·이미 커밋된 replay 시 큐 호출 0회</li>
 * </ul>
 */
@Tag("postgres")
@ActiveProfiles("test")
@DirtiesContext
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "gcs.project-id=proovy-test",
                "gcs.endpoint=http://127.0.0.1:1",
                "jwt.secret=test-jwt-secret-test-jwt-secret-0123456789",
                "oauth.kakao.client-id=test", "oauth.kakao.client-secret=test",
                "oauth.naver.client-id=test", "oauth.naver.client-secret=test",
                "openrouter.api.key=test",
                "spring.data.redis.host=127.0.0.1", "spring.data.redis.port=1",
                "spring.task.scheduling.pool.size=1",
                "proovy.subscription.plan-transition-fixed-delay-ms=3600000",
                "proovy.subscription.auto-renew-fixed-delay-ms=3600000",
                "proovy.brain.auth.mode=shared-token",
                "proovy.brain.auth.shared-token=t238-brain-token",
                "proovy.brain.request-timeout=2s",
                "proovy.brain.first-status-timeout=3s",
                "proovy.brain.stream-first-frame-timeout=4s",
                "proovy.brain.stream-idle-timeout=2s",
                "proovy.run.coordinator.enabled=true",
                "proovy.run.coordinator.instance-id=t238-worker",
                "proovy.run.coordinator.max-concurrent-runs=2",
                "proovy.run.coordinator.heartbeat-interval=300ms",
                "proovy.run.coordinator.lease-ttl=2s",
                "proovy.run.coordinator.min-dispatch-remaining=0s",
                "proovy.run.coordinator.shutdown-timeout=3s",
                "proovy.run.cancel.cleanup-timeout=5s",
                "proovy.run.dispatch.mode=cloud-tasks",
                "proovy.run.dispatch.queue-path=projects/proovy-test/locations/asia-northeast3/queues/run-wake",
                "proovy.run.dispatch.worker-target-url=http://127.0.0.1:8080/internal/v1/worker/wakes",
                "proovy.run.dispatch.worker-audience=http://127.0.0.1:8080",
                "proovy.run.dispatch.allowed-service-account-email=proovy-tasks-sa@proovy-test.iam.gserviceaccount.com",
                "proovy.run.dispatch.repair-allowed-service-account-email=proovy-repair-sa@proovy-test.iam.gserviceaccount.com",
                "proovy.run.dispatch.auth-mode=shared-token",
                "proovy.run.dispatch.shared-token=t238-worker-secret",
                "proovy.run.dispatch.repair-shared-token=t238-repair-secret",
                "proovy.run.dispatch.initial-wake-delay=2s",
                "proovy.run.dispatch.cancel-wake-delay=1s",
                "proovy.run.dispatch.commit-window=15s",
                "proovy.run.dispatch.max-generations=5",
                "proovy.run.dispatch.max-open-reservations-per-user=4"
        })
class RunDurableDispatchPostgresTest {

    private static final String WORKER_TOKEN = "t238-worker-secret";
    private static final String REPAIR_TOKEN = "t238-repair-secret";
    private static final long DAILY_CREDITS = 100;
    private static final Duration WAIT = Duration.ofSeconds(15);

    private static PostgresTestDatabase db;
    private static DispatchFakeBrain brain;

    /** loopback 가짜 Brain: stream(즉시 완료/HOLD)·status·cancel ack를 제어한다. */
    static final class DispatchFakeBrain implements AutoCloseable {
        private static final ObjectMapper JSON = new ObjectMapper();
        private static final Path MIRROR = mirror();

        private final HttpServer server;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final Map<String, CountDownLatch> holds = new ConcurrentHashMap<>();
        private final Map<String, String> cancelStates = new ConcurrentHashMap<>();
        private final Map<String, CountDownLatch> cleanupHolds = new ConcurrentHashMap<>();
        private final List<URI> retirementStatusCalls = new CopyOnWriteArrayList<>();
        private final Map<String, String> cleanupOutcomes = new ConcurrentHashMap<>();
        private final Map<String, JsonNode> lastByRun = new ConcurrentHashMap<>();
        private final Map<String, String> lastFingerprint = new ConcurrentHashMap<>();
        private final List<String> cleanupCalls = new CopyOnWriteArrayList<>();

        DispatchFakeBrain() {
            try {
                server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            server.setExecutor(pool);
            server.createContext("/internal/v1/runs/", this::handle);
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void holdStream(String requestId) {
            holds.put(requestId, new CountDownLatch(1));
        }

        void releaseStream(String requestId) {
            CountDownLatch latch = holds.remove(requestId);
            if (latch != null) {
                latch.countDown();
            }
        }

        void cancelAckState(String runId, String state) {
            cancelStates.put(runId, state);
        }

        void cleanupOutcome(String runId, String outcome) {
            cleanupOutcomes.put(runId, outcome);
        }

        void retirementTerminal(String runId, int attempt, String fence) {
            lastByRun.put(runId, JSON.createObjectNode().put("attempt", attempt).put("fence_token", fence));
            lastFingerprint.put(runId, "a".repeat(64));
        }

        CountDownLatch holdCleanup(String runId) {
            CountDownLatch latch = new CountDownLatch(1);
            cleanupHolds.put(runId, latch);
            return latch;
        }

        List<String> cleanupCalls() {
            return List.copyOf(cleanupCalls);
        }

        private void handle(HttpExchange exchange) throws IOException {
            try {
                String[] parts = exchange.getRequestURI().getPath().split("/");
                String runId = parts[4];
                if ("GET".equals(exchange.getRequestMethod())) {
                    retirementStatusCalls.add(exchange.getRequestURI());
                    JsonNode last = lastByRun.get(runId);
                    ObjectNode resp = JSON.createObjectNode()
                            .put("contract_version", "internal-run-v1")
                            .put("run_id", runId);
                    if (last == null) {
                        resp.put("state", "absent");
                    } else {
                        resp.put("state", "terminal")
                                .put("attempt", last.get("attempt").asInt())
                                .put("fence_token", last.get("fence_token").asText())
                                .put("request_fingerprint", lastFingerprint.get(runId))
                                .set("terminal", bind(load("terminal-v2/pairs/clarification.json").get("source"),
                                        runId, last, "terminal"));
                    }
                    json(exchange, 200, resp);
                    return;
                }
                byte[] raw = exchange.getRequestBody().readAllBytes();
                if (parts.length == 6 && "cancel".equals(parts[5])) {
                    String state = cancelStates.getOrDefault(runId, "terminal");
                    String outcome = "terminal".equals(state) ? "already_terminal" : "accepted";
                    ObjectNode ack = JSON.createObjectNode()
                            .put("contract_version", "internal-run-v1")
                            .put("run_id", runId)
                            .put("outcome", outcome)
                            .put("state", state);
                    json(exchange, 200, ack);
                    return;
                }
                if (parts.length == 6 && "cleanup".equals(parts[5])) {
                    cleanupCalls.add(runId);
                    CountDownLatch hold = cleanupHolds.get(runId);
                    if (hold != null) {
                        hold.await(10, TimeUnit.SECONDS);
                    }
                    String outcome = cleanupOutcomes.getOrDefault(runId, "cleaned");
                    String state = "protected".equals(outcome) ? "executing" : "absent";
                    ObjectNode resp = JSON.createObjectNode()
                            .put("contract_version", "internal-run-v1")
                            .put("run_id", runId)
                            .put("outcome", outcome)
                            .put("state", state);
                    json(exchange, 200, resp);
                    return;
                }
                if (parts.length == 6 && "stream".equals(parts[5])) {
                    JsonNode wire = JSON.readTree(raw);
                    InternalRunRequest req = InternalRunWire.read(raw, InternalRunRequest.class);
                    String requestId = wire.get("request_id").asText();
                    lastByRun.put(runId, wire);
                    lastFingerprint.put(runId, req.fingerprint().sha256());

                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    OutputStream out = exchange.getResponseBody();
                    writeFrame(out, bind(load("activity-v1/valid/input-analysis-started.json"),
                            runId, wire, "activity-1:started"));
                    CountDownLatch hold = holds.get(requestId);
                    if (hold != null) {
                        while (!hold.await(300, TimeUnit.MILLISECONDS)) {
                            out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                            out.flush();
                        }
                    }
                    writeFrame(out, bind(load("terminal-v2/pairs/clarification.json").get("source"),
                            runId, wire, "terminal"));
                    out.flush();
                    return;
                }
                json(exchange, 404, JSON.createObjectNode().put("error", "not_found"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        }

        private static ObjectNode bind(JsonNode source, String runId, JsonNode wire, String suffix) {
            ObjectNode bound = source.deepCopy();
            bound.put("run_id", runId)
                    .put("attempt", wire.get("attempt").asInt())
                    .put("fence_token", wire.get("fence_token").asText())
                    .put("source_event_id", runId + ":" + suffix)
                    .put("occurred_at", Instant.now().truncatedTo(ChronoUnit.MILLIS).toString());
            return bound;
        }

        private static void writeFrame(OutputStream out, JsonNode event) throws IOException {
            String frame = "event: " + event.get("type").asText() + "\ndata: "
                    + JSON.writeValueAsString(event) + "\n\n";
            out.write(frame.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        private static void json(HttpExchange exchange, int status, JsonNode body) throws IOException {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        private static JsonNode load(String relative) {
            try (InputStream in = Files.newInputStream(MIRROR.resolve(relative))) {
                return JSON.readTree(in);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private static Path mirror() {
            try {
                return Path.of(DispatchFakeBrain.class.getClassLoader().getResource("contracts/brain").toURI());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void close() {
            holds.values().forEach(CountDownLatch::countDown);
            cleanupHolds.values().forEach(CountDownLatch::countDown);
            server.stop(0);
            pool.shutdownNow();
        }
    }

    /** 테스트가 큐 응답(CREATED·ALREADY_EXISTS·AMBIGUOUS·UNAVAILABLE / getTask)을 결정적으로 제어하는 인메모리 큐. */
    static final class ScriptedWakeQueue implements RunWakeQueue {
        record Enqueued(String taskName, RunWakePayload payload, Duration delay) {
        }

        private final List<Enqueued> createCalls = new CopyOnWriteArrayList<>();
        private final List<String> getCalls = new CopyOnWriteArrayList<>();
        private final List<CreateOutcome> scriptedCreates = new CopyOnWriteArrayList<>();
        private final List<GetOutcome> scriptedGets = new CopyOnWriteArrayList<>();
        private final AtomicReference<Consumer<Enqueued>> onCreateHook = new AtomicReference<>();

        void reset() {
            createCalls.clear();
            getCalls.clear();
            scriptedCreates.clear();
            scriptedGets.clear();
            onCreateHook.set(null);
        }

        void onCreate(Consumer<Enqueued> hook) {
            onCreateHook.set(hook);
        }

        void scriptCreate(CreateOutcome... outcomes) {
            scriptedCreates.clear();
            scriptedCreates.addAll(List.of(outcomes));
        }

        void scriptGet(GetOutcome... outcomes) {
            scriptedGets.clear();
            scriptedGets.addAll(List.of(outcomes));
        }

        List<Enqueued> createCalls() {
            return List.copyOf(createCalls);
        }

        List<String> getCalls() {
            return List.copyOf(getCalls);
        }

        @Override
        public CreateOutcome createDelayedTask(String taskName, RunWakePayload payload, Duration delay) {
            Enqueued enqueued = new Enqueued(taskName, payload, delay);
            createCalls.add(enqueued);
            CreateOutcome outcome = !scriptedCreates.isEmpty() ? scriptedCreates.remove(0) : CreateOutcome.CREATED;
            Consumer<Enqueued> hook = onCreateHook.get();
            if (hook != null) {
                hook.accept(enqueued);
            }
            return outcome;
        }

        @Override
        public GetOutcome getTask(String taskName) {
            getCalls.add(taskName);
            if (!scriptedGets.isEmpty()) {
                return scriptedGets.remove(0);
            }
            return GetOutcome.NOT_FOUND;
        }
    }

    @TestConfiguration
    static class QueueTestConfig {
        @Bean
        @Primary
        ScriptedWakeQueue scriptedWakeQueue() {
            return new ScriptedWakeQueue();
        }
    }

    @MockitoBean
    private StorageCleanupOutboxService storageCleanupOutboxService;

    @MockitoBean
    private AccessTokenBlacklistService accessTokenBlacklistService;

    @LocalServerPort
    int port;

    @Autowired RunAdmissionService admission;
    @Autowired RunAdmissionTransaction admissionTransaction;
    @Autowired RunCancelService cancelService;
    @Autowired RunCancelFinalizer cancelFinalizer;
    @Autowired RunCoordinator coordinator;
    @Autowired RunClaimStore claimStore;
    @Autowired RunTerminalService terminalService;
    @Autowired RunRuntimeCleanupService runtimeCleanupService;
    @Autowired ObjectProvider<RunCoordinator> coordinatorProvider;
    @Autowired ObjectProvider<RunCoordinatorProperties> coordinatorPropertiesProvider;
    @Autowired RunDispatchReservationStore reservationStore;
    @Autowired RunWakeReservationCoordinator wakeCoordinator;
    @Autowired ScriptedWakeQueue queue;
    @Autowired JwtTokenProvider jwtTokenProvider;
    @Autowired RequestUsageService usageService;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void setUp() {
        db = PostgresTestDatabase.createMigrated();
        db.runScript("db/seed/product-seed.sql");
        brain = new DispatchFakeBrain();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> db.jdbcUrl());
        registry.add("spring.datasource.username", PostgresTestDatabase::adminUser);
        registry.add("spring.datasource.password", PostgresTestDatabase::adminPassword);
        registry.add("proovy.brain.base-url", () -> brain.baseUrl());
    }

    @AfterAll
    static void tearDown() {
        if (brain != null) {
            brain.close();
        }
        if (db != null) {
            db.close();
        }
    }

    @BeforeEach
    void resetQueue() {
        queue.reset();
    }

    @Test
    @DisplayName("큐 장애·모호한 응답 미해소 시 차감과 run 커밋 전에 503(RunDispatchUnavailableException)으로 차단한다")
    void queueUnavailableOrUnresolvedBlocksBeforeChargeAndRunCommit() {
        long user = newUser();
        String req1 = UUID.randomUUID().toString();
        queue.scriptCreate(CreateOutcome.UNAVAILABLE);

        assertThatThrownBy(() -> admit(user, req1))
                .isInstanceOf(RunDispatchUnavailableException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_runs WHERE request_id = ?", Long.class, req1))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM request_usage_charges WHERE request_id = ?",
                Long.class, req1)).isZero();
        assertThat(credits(user)).isEqualTo(DAILY_CREDITS);

        // AMBIGUOUS create + UNRESOLVED getTask 역시 차감·run 없이 차단한다
        String req2 = UUID.randomUUID().toString();
        queue.scriptCreate(CreateOutcome.AMBIGUOUS);
        queue.scriptGet(GetOutcome.UNRESOLVED);

        assertThatThrownBy(() -> admit(user, req2))
                .isInstanceOf(RunDispatchUnavailableException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_runs WHERE request_id = ?", Long.class, req2))
                .isZero();
        assertThat(credits(user)).isEqualTo(DAILY_CREDITS);
    }

    @Test
    @DisplayName("409 ALREADY_EXISTS + 404 tombstone이면 닫힌 이름을 재사용하지 않고 새 세대로 커밋하며 낡은 세대 wake는 200 무실행")
    void tombstoneAdvancesToFreshGenerationAndOldGenerationAcksWithoutBrainCall() throws Exception {
        long user = newUser();
        String requestId = UUID.randomUUID().toString();
        queue.scriptCreate(CreateOutcome.ALREADY_EXISTS, CreateOutcome.CREATED);
        queue.scriptGet(GetOutcome.NOT_FOUND);

        RunAdmission admitted = admit(user, requestId);

        assertThat(queue.createCalls()).hasSize(2);
        var g1 = queue.createCalls().get(0);
        var g2 = queue.createCalls().get(1);
        assertThat(g1.payload().generation()).isEqualTo(1);
        assertThat(g2.payload().generation()).isEqualTo(2);
        assertThat(g2.taskName()).isNotEqualTo(g1.taskName());
        assertThat(g1.payload().reservationId()).isEqualTo(g2.payload().reservationId());
        assertThat(queue.getCalls()).containsExactly(g1.taskName());

        // 낡은 세대(g1) wake가 도착하면 Brain을 부르지 않고 200 ACK한다
        HttpResponse<String> staleResp = postWake(g1.payload(), WORKER_TOKEN);
        assertThat(staleResp.statusCode()).isEqualTo(200);
        assertThat(runRow(admitted.runId()).get("status")).isEqualTo("PENDING");

        // 현재 세대(g2) wake가 도착하면 실행을 끝내고 200 ACK한다
        HttpResponse<String> liveResp = postWake(g2.payload(), WORKER_TOKEN);
        assertThat(liveResp.statusCode()).isEqualTo(200);
        assertThat(runRow(admitted.runId()).get("status")).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("커밋 직후 브라우저 이탈·주기 폴링 없는 상태에서도 사전 예약된 wake로 완료되며 중복 전달은 멱등이다")
    void preReservedWakeCompletesWithoutPollingOrBrowserAndIsIdempotent() throws Exception {
        long user = newUser();
        String requestId = UUID.randomUUID().toString();

        // cloud-tasks 모드에서는 coordinator 주기 폴링이 돌지 않는다
        assertThat(coordinator.isLeader()).isFalse();

        RunAdmission admitted = admit(user, requestId);
        assertThat(queue.createCalls()).hasSize(1);
        RunWakePayload wake = queue.createCalls().get(0).payload();

        // 폴링이 없으므로 wake 전까지 PENDING 유지(브라우저가 커밋 직후 사라져도 사전 예약된 wake가 남아 있음)
        Thread.sleep(400);
        assertThat(runRow(admitted.runId()).get("status")).isEqualTo("PENDING");

        // 동일 requestId 재접수(replay)는 큐를 다시 부르지 않는다
        RunAdmission replayed = admit(user, requestId);
        assertThat(replayed.outcome()).isEqualTo(RunAdmission.Outcome.REPLAYED);
        assertThat(replayed.runId()).isEqualTo(admitted.runId());
        assertThat(queue.createCalls()).hasSize(1);

        // 사전 예약된 wake 전달 → 완료 확정 → 200 OK
        HttpResponse<String> first = postWake(wake, WORKER_TOKEN);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(runRow(admitted.runId()).get("status")).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM request_usage_charges WHERE request_id = ?",
                Long.class, requestId)).isEqualTo(1);

        // 완료 뒤 중복 wake 전달 → 200 OK, 재실행·이중 과금 없음
        HttpResponse<String> dup = postWake(wake, WORKER_TOKEN);
        assertThat(dup.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_run_events WHERE run_id = ? AND event_type = 'run.completed'",
                Long.class, admitted.runId())).isEqualTo(1);
    }

    @Test
    @DisplayName("사전 커밋 고아 예약은 window 안이면 503 재시도, 만료 뒤 CLOSED·200 ACK(Brain 0회)되고 늦은 커밋을 차단한다")
    void preCommitOrphanRetriesInsideWindowThenClosesAndBlocksLateCommit() throws Exception {
        long user = newUser();
        String requestId = UUID.randomUUID().toString();
        ConversationRunRequest req = new ConversationRunRequest(requestId, null, "고아 예약 테스트", null, null, null, null, null);
        BrowserRequestFingerprint fp = BrowserRequestFingerprint.of(req);

        // 1) 큐에 wake는 살아있지만 아직 admission 커밋 전(크래시/지연)
        var proven = wakeCoordinator.reserveForAdmission(user, requestId, fp.sha256());
        ReservationFence fence = proven.fence();
        RunWakePayload wake = queue.createCalls().get(0).payload();

        // 2) commit_expires_at 이전에는 503(재시도) — 아직 커밋될 수 있으므로 조기 ACK 금지
        HttpResponse<String> early = postWake(wake, WORKER_TOKEN);
        assertThat(early.statusCode()).isEqualTo(503);
        assertThat(reservationStore.findById(fence.reservationId()).orElseThrow().state())
                .isEqualTo(RunDispatchReservationStore.State.OPEN);

        // 3) commit window 만료 시 worker가 원자적으로 CLOSED 전환 뒤 Brain 호출 없이 200 ACK
        jdbc.update("UPDATE run_dispatch_reservations SET commit_expires_at = now() - interval '1 second' WHERE reservation_id = ?",
                fence.reservationId());
        HttpResponse<String> expired = postWake(wake, WORKER_TOKEN);
        assertThat(expired.statusCode()).isEqualTo(200);
        assertThat(reservationStore.findById(fence.reservationId()).orElseThrow().state())
                .isEqualTo(RunDispatchReservationStore.State.CLOSED);

        // 4) 닫힌 펜스로 뒤늦게 커밋하려는 admission 트랜잭션은 롤백되고 run·차감을 남기지 않는다
        assertThatThrownBy(() -> admissionTransaction.admit(user, req, fp, fence))
                .isInstanceOf(RunDispatchUnavailableException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_runs WHERE request_id = ?", Long.class, requestId))
                .isZero();
        assertThat(credits(user)).isEqualTo(DAILY_CREDITS);
    }

    @Test
    @DisplayName("진행 중 중복 wake는 live lease를 200으로 삼키지 않고 503 반환, 만료 뒤 재전달은 같은 attempt로 terminal 회수")
    void duplicateDeliveryReturns503WhileLiveLeaseAndRecoversAfterLeaseExpiry() throws Exception {
        long user = newUser();
        String requestId = UUID.randomUUID().toString();
        brain.holdStream(requestId);
        RunAdmission admitted = admit(user, requestId);
        RunWakePayload wake = queue.createCalls().get(0).payload();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HttpResponse<String>> firstCall = pool.submit(() -> postWake(wake, WORKER_TOKEN));
            await(() -> "RUNNING".equals(runRow(admitted.runId()).get("status")));

            // Worker 1이 활성 lease를 보유 중일 때 중복 wake는 절대 200을 반환하지 않고 503을 반환한다
            HttpResponse<String> duplicate = postWake("/internal/v1/worker/runs/execute", wake, WORKER_TOKEN);
            assertThat(duplicate.statusCode()).isEqualTo(503);
            assertThat(runRow(admitted.runId()).get("status")).isEqualTo("RUNNING");

            // Worker 1 크래시 시뮬레이션(coordinator.stop() → lease 즉시 만료, Brain은 terminal 저장)
            coordinator.stop();
            try {
                assertThat(jdbc.queryForObject("SELECT lease_expires_at <= now() FROM ai_runs WHERE run_id = ?",
                        Boolean.class, admitted.runId())).isTrue();
            } finally {
                brain.releaseStream(requestId);
                coordinator.start();
            }
            HttpResponse<String> interrupted = firstCall.get(15, TimeUnit.SECONDS);
            assertThat(interrupted.statusCode()).isEqualTo(503);

            // 재전달 wake가 stale lease를 같은 attempt·fence로 인수(RECOVER)해 status로 저장 terminal을 확정하고 200 반환
            HttpResponse<String> recovered = postWake("/internal/v1/worker/runs/execute", wake, WORKER_TOKEN);
            assertThat(recovered.statusCode()).isEqualTo(200);
            Map<String, Object> row = runRow(admitted.runId());
            assertThat(row.get("status")).isEqualTo("COMPLETED");
            assertThat(row.get("attempt")).isEqualTo(1);
            assertThat(row.get("recovery_count")).isEqualTo(1);
        } finally {
            brain.releaseStream(requestId);
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("P1#5: /internal/v1/worker/runs/repair는 무토큰 401·일반 워커 토큰 403으로 차단하고 별도 repair 권한만 허용한다")
    void authenticatedRepairSettlesOverdueRunsAndRejectsUnauthenticated() throws Exception {
        HttpRequest unauth = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/internal/v1/worker/runs/repair"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        assertThat(http.send(unauth, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);

        // 일반 Cloud Tasks 워커 토큰(ROLE_INTERNAL_WORKER)은 /runs/repair에 접근할 수 없다(403)
        HttpRequest workerOnRepair = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/internal/v1/worker/runs/repair"))
                .header("Authorization", "Bearer " + WORKER_TOKEN)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        assertThat(http.send(workerOnRepair, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        // 반대로 repair 전용 토큰(ROLE_INTERNAL_REPAIR)은 일반 /runs/execute에 접근할 수 없다(403)
        HttpResponse<String> repairOnExecute = postWake("/internal/v1/worker/runs/execute",
                new RunWakePayload(UUID.randomUUID(), RunWakeOperation.ADMIT_RUN, 1), REPAIR_TOKEN);
        assertThat(repairOnExecute.statusCode()).isEqualTo(403);

        long user = newUser();
        UUID overdueRunId = UUID.randomUUID();
        String overdueReqId = UUID.randomUUID().toString();
        tx.executeWithoutResult(status -> {
            long noteId = jdbc.queryForObject("""
                    INSERT INTO notes (user_id, title, created_at, updated_at) VALUES (?, 'repair', now(), now()) RETURNING note_id
                    """, Long.class, user);
            UUID uMsg = UUID.randomUUID();
            UUID aMsg = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO chat_messages (message_id, note_id, role, status, user_input, plain_text, created_at)
                    VALUES (?, ?, 'USER', 'COMPLETED', '{"text":"r"}', 'r', now()),
                           (?, ?, 'ASSISTANT', 'PENDING', NULL, NULL, now() + interval '1 microsecond')
                    """, uMsg, noteId, aMsg, noteId);
            jdbc.update("""
                    INSERT INTO ai_runs (run_id, request_id, user_id, note_id, user_message_id, assistant_message_id,
                                         request_fingerprint, request_snapshot, policy_snapshot, budget_policy_version,
                                         request_deadline_at, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, '{"input":{"text":"r"}}', '{"limits":{}}', 'budget-v1',
                            now() - interval '1 second', now() - interval '4 minutes')
                    """, overdueRunId, overdueReqId, user, noteId, uMsg, aMsg, "b".repeat(64));
            usageService.chargeRequest(user, overdueReqId, overdueRunId);
        });

        HttpRequest authed = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/internal/v1/worker/runs/repair"))
                .header("Authorization", "Bearer " + REPAIR_TOKEN)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> resp = http.send(authed, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(runRow(overdueRunId).get("status")).isEqualTo("FAILED");
        assertThat(runRow(overdueRunId).get("failure_code")).isEqualTo(RunFailureCode.TIMEOUT.wireValue());
        assertThat(credits(user)).isEqualTo(DAILY_CREDITS);
    }

    @Test
    @DisplayName("불변 3분 deadline 경과 뒤 도착한 wake는 Brain 호출 없이 expireDeadline·보상 후 200 ACK한다")
    void overdueWakeExpiresDeadlineWithCompensationAndNoNewSolve() throws Exception {
        long user = newUser();
        String requestId = UUID.randomUUID().toString();
        RunAdmission admitted = admit(user, requestId);
        RunWakePayload wake = queue.createCalls().get(0).payload();

        // 테스트용으로 deadline을 과거로 당기기 위해 trigger를 우회하지 않고, DB clock이 지나간 상황을 위해
        // 만료된 PENDING 행에 COMMITTED 예약을 바인딩해 검증한다.
        long user2 = newUser();
        UUID overdueRunId = UUID.randomUUID();
        String overdueReqId = UUID.randomUUID().toString();
        UUID resId = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            long noteId = jdbc.queryForObject("""
                    INSERT INTO notes (user_id, title, created_at, updated_at) VALUES (?, 'overdue', now(), now()) RETURNING note_id
                    """, Long.class, user2);
            UUID uMsg = UUID.randomUUID();
            UUID aMsg = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO chat_messages (message_id, note_id, role, status, user_input, plain_text, created_at)
                    VALUES (?, ?, 'USER', 'COMPLETED', '{"text":"x"}', 'x', now()),
                           (?, ?, 'ASSISTANT', 'PENDING', NULL, NULL, now() + interval '1 microsecond')
                    """, uMsg, noteId, aMsg, noteId);
            jdbc.update("""
                    INSERT INTO ai_runs (run_id, request_id, user_id, note_id, user_message_id, assistant_message_id,
                                         request_fingerprint, request_snapshot, policy_snapshot, budget_policy_version,
                                         request_deadline_at, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, '{"input":{"text":"x"}}', '{"limits":{}}', 'budget-v1',
                            now() - interval '1 second', now() - interval '4 minutes')
                    """, overdueRunId, overdueReqId, user2, noteId, uMsg, aMsg, "a".repeat(64));
            usageService.chargeRequest(user2, overdueReqId, overdueRunId);
            jdbc.update("""
                    INSERT INTO run_dispatch_reservations
                        (reservation_id, operation, binding_key, user_id, run_id, generation, state, task_name,
                         wake_proven_at, commit_expires_at)
                    VALUES (?, 'ADMIT_RUN', ?, ?, ?, 1, 'COMMITTED', 'projects/p/locations/r/queues/q/tasks/t-overdue',
                            now(), now() + interval '15 seconds')
                    """, resId, overdueReqId, user2, overdueRunId);
        });

        HttpResponse<String> resp = postWake(new RunWakePayload(resId, RunWakeOperation.ADMIT_RUN, 1), WORKER_TOKEN);
        assertThat(resp.statusCode()).isEqualTo(200);
        Map<String, Object> row = runRow(overdueRunId);
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("failure_code")).isEqualTo(RunFailureCode.TIMEOUT.wireValue());
        assertThat(credits(user2)).isEqualTo(DAILY_CREDITS);

        // 첫 번째 run도 정리
        assertThat(postWake(wake, WORKER_TOKEN).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("취소: PENDING은 큐 호출 없이 즉시 CANCELED, RUNNING은 사전 CANCEL_RUN wake 예약 뒤 CANCELING·워커 확정")
    void cancelPendingUsesNoQueueAndCancelRunningReservesWakeBeforeCommitting() throws Exception {
        // 1) PENDING 취소는 큐 호출 0회로 원자적 CANCELED + 보상
        long user1 = newUser();
        RunAdmission pendingRun = admit(user1, UUID.randomUUID().toString());
        int callsAfterAdmit = queue.createCalls().size();
        RunCancelResult pendingResult = cancelService.cancel(user1, pendingRun.runId().toString(), null);
        assertThat(pendingResult.status()).isEqualTo(PublicRunStatus.CANCELED);
        assertThat(pendingResult.outcome()).isEqualTo(CancelOutcome.ACCEPTED);
        assertThat(queue.createCalls()).hasSize(callsAfterAdmit);
        assertThat(credits(user1)).isEqualTo(DAILY_CREDITS);

        // 2) RUNNING 취소는 사전 CANCEL_RUN wake가 실패하면 CANCELING으로 전이하지 않는다
        long user2 = newUser();
        String req2 = UUID.randomUUID().toString();
        brain.holdStream(req2);
        RunAdmission runningRun = admit(user2, req2);
        RunWakePayload admitWake = queue.createCalls().get(queue.createCalls().size() - 1).payload();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HttpResponse<String>> runningWorker = pool.submit(() -> postWake(admitWake, WORKER_TOKEN));
            await(() -> "RUNNING".equals(runRow(runningRun.runId()).get("status")));

            queue.scriptCreate(CreateOutcome.UNAVAILABLE);
            assertThatThrownBy(() -> cancelService.cancel(user2, runningRun.runId().toString(), null))
                    .isInstanceOf(RunDispatchUnavailableException.class);
            assertThat(runRow(runningRun.runId()).get("status")).isEqualTo("RUNNING");

            // 큐 정상 시 CANCEL_RUN 사전 예약 뒤 CANCELING 커밋
            queue.scriptCreate(CreateOutcome.CREATED);
            brain.cancelAckState(runningRun.runId().toString(), "canceling");
            RunCancelResult canceling = cancelService.cancel(user2, runningRun.runId().toString(), null);
            assertThat(canceling.status()).isEqualTo(PublicRunStatus.CANCELING);
            RunWakePayload cancelWake = queue.createCalls().get(queue.createCalls().size() - 1).payload();
            assertThat(cancelWake.operation()).isEqualTo(RunWakeOperation.CANCEL_RUN);

            // Brain이 아직 canceling이면 CANCEL_RUN wake도 503(책임 유지)
            HttpResponse<String> stillCanceling = postWake("/internal/v1/worker/runs/cancel-finalize", cancelWake, WORKER_TOKEN);
            assertThat(stillCanceling.statusCode()).isEqualTo(503);
            assertThat(runRow(runningRun.runId()).get("status")).isEqualTo("CANCELING");

            // Brain이 terminal(run.canceled)을 답하면 200 OK + CANCELED 확정 (confirm 시 coordinator.release로 worker도 종료)
            brain.cancelAckState(runningRun.runId().toString(), "terminal");
            HttpResponse<String> confirmed = postWake("/internal/v1/worker/runs/cancel-finalize", cancelWake, WORKER_TOKEN);
            assertThat(confirmed.statusCode()).isEqualTo(200);
            assertThat(runRow(runningRun.runId()).get("status")).isEqualTo("CANCELED");
            brain.releaseStream(req2);
            assertThat(runningWorker.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        } finally {
            brain.releaseStream(req2);
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("내부 워커 엔드포인트는 무토큰 401, 사용자 JWT 403, 위조 토큰 403으로 fail-closed 차단한다")
    void internalWorkerEndpointRejectsUnauthenticatedAndUserJwt() throws Exception {
        RunWakePayload payload = new RunWakePayload(UUID.randomUUID(), RunWakeOperation.ADMIT_RUN, 1);

        // 무토큰 → 401
        HttpResponse<String> noAuth = postWake(payload, null);
        assertThat(noAuth.statusCode()).isEqualTo(401);

        // 사용자 JWT → 403
        String userJwt = jwtTokenProvider.generateTokens(newUser()).accessToken();
        HttpResponse<String> withUserJwt = postWake(payload, userJwt);
        assertThat(withUserJwt.statusCode()).isEqualTo(403);

        // 위조 토큰 → 403
        HttpResponse<String> wrongToken = postWake(payload, "wrong-worker-token");
        assertThat(wrongToken.statusCode()).isEqualTo(403);

        // 정상 워커 토큰(없는 예약) → 200 CLOSED_OR_STALE
        HttpResponse<String> ok = postWake(payload, WORKER_TOKEN);
        assertThat(ok.statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("권한 없음(RUN4041)·잔액 부족(RUN4021) 요청은 큐에 어떤 태스크도 등록하지 않는다")
    void unauthorizedOrZeroBalanceRequestCreatesNoWakeTask() {
        long brokeUser = newUserWithCredits(0);
        assertThatThrownBy(() -> admit(brokeUser, UUID.randomUUID().toString()))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .satisfies(e -> assertThat(((RunAdmissionRejectedException) e).getErrorCode())
                        .isEqualTo(ErrorCode.RUN4021));
        assertThat(queue.createCalls()).isEmpty();

        long user = newUser();
        ObjectNode badNote = mapper.createObjectNode();
        badNote.put("requestId", UUID.randomUUID().toString());
        badNote.put("noteId", "999999999");
        badNote.put("text", "없는 노트");
        assertThatThrownBy(() -> admission.admit(user, badNote))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .satisfies(e -> assertThat(((RunAdmissionRejectedException) e).getErrorCode())
                        .isEqualTo(ErrorCode.RUN4041));
        assertThat(queue.createCalls()).isEmpty();
    }

    @Test
    @DisplayName("P1#1: Note 잠금 대기가 commit_expires_at 만료를 넘기면 트랜잭션 시작 시각이 아닌 clock_timestamp()로 커밋을 거부한다")
    void admissionLockWaitCrossingRealExpiryIsRejectedByFreshDbClock() throws Exception {
        long user = newUser();
        long noteId = jdbc.queryForObject("""
                INSERT INTO notes (user_id, title, created_at, updated_at) VALUES (?, 'lock-expiry', now(), now())
                RETURNING note_id
                """, Long.class, user);
        String requestId = UUID.randomUUID().toString();
        ConversationRunRequest req = new ConversationRunRequest(
                requestId, String.valueOf(noteId), "잠금 만료 경합 테스트", null, null, null, null, null);
        BrowserRequestFingerprint fp = BrowserRequestFingerprint.of(req);

        var proven = wakeCoordinator.reserveForAdmission(user, requestId, fp.sha256());
        ReservationFence fence = proven.fence();
        // 실제 만료 시각을 지금부터 1200ms 뒤로 설정하고, 별도 세션에서 pg_blocking_pids(pid)로
        // 정확히 blocker PID에 의해 admission 세션이 만료 전에 차단됐음을 관찰한 뒤 만료를 넘겨 해제한다.
        jdbc.update("""
                UPDATE run_dispatch_reservations
                SET commit_expires_at = clock_timestamp() + interval '1200 milliseconds'
                WHERE reservation_id = ?
                """, fence.reservationId());
        Instant expiresAt = reservationStore.findById(fence.reservationId()).orElseThrow().commitExpiresAt();

        CountDownLatch noteLockHeld = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        AtomicInteger blockerPid = new AtomicInteger();
        AtomicReference<Boolean> waitedBeforeExpiry = new AtomicReference<>(false);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> blocker = pool.submit(() -> tx.executeWithoutResult(status -> {
                blockerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                jdbc.queryForList("SELECT note_id FROM notes WHERE note_id = ? FOR NO KEY UPDATE",
                        Long.class, noteId);
                noteLockHeld.countDown();
                try {
                    releaseBlocker.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(noteLockHeld.await(5, TimeUnit.SECONDS)).isTrue();

            // 별도 세션(blocker 트랜잭션 밖)에서 blockerPid가 실제 대기 세션을 차단 중인지 관찰
            Future<?> observer = pool.submit(() -> {
                try {
                    int bPid = blockerPid.get();
                    Instant observeUntil = expiresAt.plusMillis(300);
                    while (Instant.now().isBefore(observeUntil)) {
                        Boolean blockedByExactPid = jdbc.queryForObject("""
                                SELECT EXISTS (
                                    SELECT 1 FROM pg_stat_activity
                                    WHERE pid <> ?
                                      AND wait_event_type = 'Lock'
                                      AND ? = ANY(pg_blocking_pids(pid))
                                      AND query ILIKE '%SELECT status FROM notes WHERE note_id%'
                                      AND query ILIKE '%FOR NO KEY UPDATE%'
                                )
                                """, Boolean.class, bPid, bPid);
                        if (Boolean.TRUE.equals(blockedByExactPid)) {
                            waitedBeforeExpiry.set(reservationStore.currentDbWallClock().isBefore(expiresAt));
                            break;
                        }
                        Thread.sleep(15);
                    }
                    while (!reservationStore.currentDbWallClock().isAfter(expiresAt.plusMillis(150))) {
                        Thread.sleep(25);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    releaseBlocker.countDown();
                }
            });

            assertThatThrownBy(() -> admissionTransaction.admit(user, req, fp, fence))
                    .isInstanceOf(RunDispatchUnavailableException.class);
            observer.get(10, TimeUnit.SECONDS);
            blocker.get(10, TimeUnit.SECONDS);

            assertThat(waitedBeforeExpiry.get())
                    .as("admission session must be blocked by exact blockerPid before commit_expires_at").isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_runs WHERE request_id = ?",
                    Long.class, requestId)).isZero();
            assertThat(credits(user)).isEqualTo(DAILY_CREDITS);
        } finally {
            releaseBlocker.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("P1#1: Cancel 잠금 대기가 commit_expires_at 만료를 넘기면 clock_timestamp()로 CANCELING 커밋을 거부한다")
    void cancelLockWaitCrossingRealExpiryIsRejectedByFreshDbClock() throws Exception {
        long user = newUser();
        String reqId = UUID.randomUUID().toString();
        brain.holdStream(reqId);
        RunAdmission runningRun = admit(user, reqId);
        RunWakePayload admitWake = queue.createCalls().get(queue.createCalls().size() - 1).payload();

        ExecutorService pool = Executors.newFixedThreadPool(3);
        AtomicReference<Boolean> waitedBeforeExpiry = new AtomicReference<>(false);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        try {
            Future<HttpResponse<String>> runningWorker = pool.submit(() -> postWake(admitWake, WORKER_TOKEN));
            await(() -> "RUNNING".equals(runRow(runningRun.runId()).get("status")));

            CountDownLatch runLockHeld = new CountDownLatch(1);
            AtomicInteger blockerPid = new AtomicInteger();
            AtomicReference<Future<?>> lockHolder = new AtomicReference<>();
            AtomicReference<Future<?>> observerRef = new AtomicReference<>();
            // CANCEL_RUN 사전 예약 직후 commit_expires_at을 1200ms 뒤로 당기고, 별도 세션에서
            // pg_blocking_pids(pid)로 cancel 세션이 blockerPid에 차단됐음을 만료 전에 관찰한 뒤 해제한다.
            queue.onCreate(enqueued -> {
                if (enqueued.payload().operation() == RunWakeOperation.CANCEL_RUN) {
                    jdbc.update("""
                            UPDATE run_dispatch_reservations
                            SET commit_expires_at = clock_timestamp() + interval '1200 milliseconds'
                            WHERE reservation_id = ?
                            """, enqueued.payload().reservationId());
                    Instant expiresAt = reservationStore.findById(enqueued.payload().reservationId())
                            .orElseThrow().commitExpiresAt();
                    lockHolder.set(pool.submit(() -> tx.executeWithoutResult(status -> {
                        blockerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                        jdbc.queryForList("SELECT run_id FROM ai_runs WHERE run_id = ? FOR UPDATE",
                                UUID.class, runningRun.runId());
                        runLockHeld.countDown();
                        try {
                            releaseBlocker.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    })));
                    try {
                        runLockHeld.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    observerRef.set(pool.submit(() -> {
                        try {
                            int bPid = blockerPid.get();
                            Instant observeUntil = expiresAt.plusMillis(300);
                            while (Instant.now().isBefore(observeUntil)) {
                                Boolean blockedByExactPid = jdbc.queryForObject("""
                                        SELECT EXISTS (
                                            SELECT 1 FROM pg_stat_activity
                                            WHERE pid <> ?
                                              AND wait_event_type = 'Lock'
                                              AND ? = ANY(pg_blocking_pids(pid))
                                              AND query ILIKE '%cancel_requested_from, last_event_seq%FROM ai_runs WHERE run_id%'
                                              AND query ILIKE '%FOR UPDATE%'
                                        )
                                        """, Boolean.class, bPid, bPid);
                                if (Boolean.TRUE.equals(blockedByExactPid)) {
                                    waitedBeforeExpiry.set(reservationStore.currentDbWallClock().isBefore(expiresAt));
                                    break;
                                }
                                Thread.sleep(15);
                            }
                            while (!reservationStore.currentDbWallClock().isAfter(expiresAt.plusMillis(150))) {
                                Thread.sleep(25);
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            releaseBlocker.countDown();
                        }
                    }));
                }
            });

            assertThatThrownBy(() -> cancelService.cancel(user, runningRun.runId().toString(), null))
                    .isInstanceOf(RunDispatchUnavailableException.class);
            if (observerRef.get() != null) {
                observerRef.get().get(10, TimeUnit.SECONDS);
            }
            if (lockHolder.get() != null) {
                lockHolder.get().get(10, TimeUnit.SECONDS);
            }
            assertThat(waitedBeforeExpiry.get())
                    .as("cancel session must be blocked by exact blockerPid before commit_expires_at").isTrue();
            assertThat(runRow(runningRun.runId()).get("status")).isEqualTo("RUNNING");
            brain.releaseStream(reqId);
            assertThat(runningWorker.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        } finally {
            queue.onCreate(null);
            releaseBlocker.countDown();
            brain.releaseStream(reqId);
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("P1#4: 병렬 예약 요청은 사용자 advisory 잠금으로 오픈 쿼터를 초과할 수 없으며 재오픈도 쿼터를 지킨다")
    void parallelReservationsRespectPerUserQuotaIncludingReopen() throws Exception {
        long user = newUser();
        int threads = 8;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rateLimited = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        wakeCoordinator.reserveForAdmission(user, "quota-req-" + idx + "-" + UUID.randomUUID(),
                                "f".repeat(64));
                        succeeded.incrementAndGet();
                    } catch (RunAdmissionRejectedException e) {
                        if (e.getErrorCode() == ErrorCode.RUN4291) {
                            rateLimited.incrementAndGet();
                        } else {
                            throw e;
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        // max-open-reservations-per-user=4
        assertThat(succeeded.get()).isEqualTo(4);
        assertThat(rateLimited.get()).isEqualTo(4);
        assertThat(queue.createCalls()).hasSize(4);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM run_dispatch_reservations
                WHERE user_id = ? AND state = 'OPEN' AND commit_expires_at > clock_timestamp()
                """, Integer.class, user)).isEqualTo(4);

        // 1건을 닫고 새 바인딩으로 4번째 자리를 채운 뒤 닫힌 행을 advanceGeneration으로 재오픈하면 QUOTA_EXCEEDED로 차단된다.
        UUID closedResId = queue.createCalls().get(0).payload().reservationId();
        reservationStore.closeIfOpen(closedResId, 1);
        wakeCoordinator.reserveForAdmission(user, "quota-fill-" + UUID.randomUUID(), "f".repeat(64));
        var reopen = reservationStore.advanceGeneration(
                closedResId, 1, "projects/proovy-test/locations/asia-northeast3/queues/run-wake",
                Duration.ofSeconds(15), 5, 4);
        assertThat(reopen.status()).isEqualTo(RunDispatchReservationStore.AdvanceStatus.QUOTA_EXCEEDED);
    }

    @Test
    @DisplayName("P1#4: 소유 Note라도 부적격 turnAttachmentIds·viewerFocus는 큐 호출 전에 RUN4221로 차단된다")
    void invalidTurnAttachmentOrViewerFocusOnOwnedNoteCreatesNoWakeTask() {
        long user = newUser();
        long noteId = jdbc.queryForObject("""
                INSERT INTO notes (user_id, title, created_at, updated_at) VALUES (?, 'preflight-ref', now(), now())
                RETURNING note_id
                """, Long.class, user);

        // 존재하지 않는(또는 타인 소유) turnAttachmentId
        ObjectNode badAttachment = mapper.createObjectNode();
        badAttachment.put("requestId", UUID.randomUUID().toString());
        badAttachment.put("noteId", String.valueOf(noteId));
        badAttachment.put("text", "첨부 확인");
        badAttachment.putArray("turnAttachmentIds").add(UUID.randomUUID().toString());

        assertThatThrownBy(() -> admission.admit(user, badAttachment))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .satisfies(e -> assertThat(((RunAdmissionRejectedException) e).getErrorCode())
                        .isEqualTo(ErrorCode.RUN4221));
        assertThat(queue.createCalls()).isEmpty();

        // 소유하지 않은/없는 viewerFocus assetId
        ObjectNode badViewer = mapper.createObjectNode();
        badViewer.put("requestId", UUID.randomUUID().toString());
        badViewer.put("noteId", String.valueOf(noteId));
        badViewer.put("text", "뷰어 확인");
        ObjectNode focus = badViewer.putObject("viewerFocus");
        focus.put("noteAssetId", "999999999");
        focus.put("page", 1);

        assertThatThrownBy(() -> admission.admit(user, badViewer))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .satisfies(e -> assertThat(((RunAdmissionRejectedException) e).getErrorCode())
                        .isEqualTo(ErrorCode.RUN4221));
        assertThat(queue.createCalls()).isEmpty();
    }

    @Test
    @DisplayName("P1#2: 다중 워커 동시 claim 경합에서도 공유 DB 잠금으로 전역 슬롯 상한(maxConcurrentRuns)을 절대 초과하지 않는다")
    void concurrentMultiWorkerClaimsEnforceGlobalDbSlotCapAtomically() throws Exception {
        // 외부 워커가 DB 슬롯 1개를 이미 점유 중(로컬 semaphore permit은 소비하지 않은 상태) -> 남은 전역 슬롯은 1개(max=2)
        long externalUser = newUser();
        RunAdmission externalRun = admit(externalUser, UUID.randomUUID().toString());
        var externalClaim = claimStore.claimById(
                externalRun.runId(), "external-worker", "fence-ext-" + UUID.randomUUID(),
                Duration.ofSeconds(60), Duration.ZERO, 2);
        assertThat(externalClaim.outcome()).isEqualTo(RunClaimStore.ClaimByIdOutcome.CLAIMED);

        // 3개의 서로 다른 PENDING run을 3개 스레드가 동시에 claim 경합
        List<UUID> pendingIds = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            pendingIds.add(admit(newUser(), UUID.randomUUID().toString()).runId());
        }

        CyclicBarrier barrier = new CyclicBarrier(3);
        AtomicInteger claimedCount = new AtomicInteger();
        AtomicInteger saturatedCount = new AtomicInteger();
        List<UUID> winners = new CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                final int idx = i;
                final UUID runId = pendingIds.get(i);
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        var res = claimStore.claimById(runId, "worker-" + idx, "fence-" + idx + "-" + UUID.randomUUID(),
                                Duration.ofSeconds(60), Duration.ZERO, 2);
                        if (res.outcome() == RunClaimStore.ClaimByIdOutcome.CLAIMED) {
                            claimedCount.incrementAndGet();
                            winners.add(runId);
                        } else if (res.outcome() == RunClaimStore.ClaimByIdOutcome.SATURATED) {
                            saturatedCount.incrementAndGet();
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }

            assertThat(claimedCount.get()).isEqualTo(1);
            assertThat(saturatedCount.get()).isEqualTo(2);
            assertThat(claimStore.countActiveExecutions()).isEqualTo(2);

            // HTTP 워커로 남은 PENDING run을 깨우면 전역 슬롯 포화로 429를 반환한다.
            UUID remainingPending = pendingIds.stream().filter(id -> !winners.contains(id)).findFirst().orElseThrow();
            UUID resId = jdbc.queryForObject(
                    "SELECT reservation_id FROM run_dispatch_reservations WHERE run_id = ? AND operation = 'ADMIT_RUN'",
                    UUID.class, remainingPending);
            HttpResponse<String> satResp = postWake(new RunWakePayload(resId, RunWakeOperation.ADMIT_RUN, 1), WORKER_TOKEN);
            assertThat(satResp.statusCode()).isEqualTo(429);
        } finally {
            pool.shutdownNow();
            // 다른 테스트에 슬롯이 남지 않도록 정리한다.
            terminalService.failByServer(externalRun.runId(), 1, externalClaim.claim().fenceToken(),
                    "external-worker", RunFailureCode.INTERNAL_ERROR, true);
            for (UUID winner : winners) {
                Map<String, Object> r = runRow(winner);
                terminalService.failByServer(winner, (int) r.get("attempt"), (String) r.get("fence_token"),
                        (String) r.get("lease_owner"), RunFailureCode.INTERNAL_ERROR, true);
            }
        }
    }

    @Test
    @DisplayName("P1#2: lease 만료 후 새 소유자가 인수한 run을 구 소유자의 지연 Server 실패가 덮어쓸 수 없다")
    void staleLeaseOwnerCannotOverwriteTakeoverWithServerFailure() throws Exception {
        long user = newUser();
        String reqId = UUID.randomUUID().toString();
        RunAdmission admitted = admit(user, reqId);
        RunWakePayload wake = queue.createCalls().get(queue.createCalls().size() - 1).payload();

        String fence = "fence-stale-" + UUID.randomUUID();
        var oldClaim = claimStore.claimById(admitted.runId(), "worker-old", fence,
                Duration.ofSeconds(30), Duration.ZERO, 2);
        assertThat(oldClaim.outcome()).isEqualTo(RunClaimStore.ClaimByIdOutcome.CLAIMED);

        // worker-old lease 만료 → worker-new가 동일 attempt·fence로 인수
        jdbc.update("UPDATE ai_runs SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE run_id = ?",
                admitted.runId());
        var takeover = claimStore.takeOverById(admitted.runId(), "worker-new", Duration.ofSeconds(30));
        assertThat(takeover).isPresent();
        assertThat(takeover.get().claim().attempt()).isEqualTo(1);
        assertThat(takeover.get().claim().fenceToken()).isEqualTo(fence);

        // 지연된 worker-old가 같은 attempt·fence로 Server 실패 확정을 시도해도 lease_owner 불일치로 STALE_FENCE 거부된다
        TerminalSettlement staleAttempt = terminalService.failByServer(
                admitted.runId(), 1, fence, "worker-old", RunFailureCode.PROVIDER_ERROR, true);
        assertThat(staleAttempt.outcome()).isEqualTo(TerminalSettlement.Outcome.STALE_FENCE);
        assertThat(runRow(admitted.runId()).get("status")).isEqualTo("RUNNING");
        assertThat(runRow(admitted.runId()).get("lease_owner")).isEqualTo("worker-new");

        // 현재 소유자(worker-new)가 lease를 넘긴 뒤 정상 복구/완료 가능
        jdbc.update("UPDATE ai_runs SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE run_id = ?",
                admitted.runId());
        HttpResponse<String> recovered = postWake(wake, WORKER_TOKEN);
        assertThat(recovered.statusCode()).isEqualTo(200);
        assertThat(runRow(admitted.runId()).get("status")).isEqualTo("COMPLETED");
        assertThat(runRow(admitted.runId()).get("runtime_cleanup_at")).isNotNull();
    }

    @Test
    @DisplayName("P1#3: terminal 확정 시 runtime_cleanup_at이 원자 기록되며, 누락 행의 인계 실패 시 200 ACK 대신 503을 반환한다")
    void terminalCleanupHandoffIsAtomicAndWorkerReturns503OnHandoffFailure() throws Exception {
        long user = newUser();
        String reqId = UUID.randomUUID().toString();
        RunAdmission admitted = admit(user, reqId);
        RunWakePayload wake = queue.createCalls().get(queue.createCalls().size() - 1).payload();

        // 1) 정상 완료 시 RunTerminalService 트랜잭션 안에서 runtime_cleanup_at이 원자적으로 기록된다.
        HttpResponse<String> ok = postWake(wake, WORKER_TOKEN);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(runRow(admitted.runId()).get("status")).isEqualTo("COMPLETED");
        assertThat(runRow(admitted.runId()).get("runtime_cleanup_at")).isNotNull();

        // 2) terminal 직후 cleanup 인계가 누락된 상태(attempt=1, runtime_cleanup_at=NULL, outbox 없음) + DB 장애 주입 시
        //    워커는 절대 200으로 삼키지 않고 503을 반환해 재시도를 유지한다.
        jdbc.update("UPDATE ai_runs SET runtime_cleanup_at = NULL WHERE run_id = ?", admitted.runId());
        jdbc.update("DELETE FROM run_runtime_cleanup_outbox WHERE run_id = ?", admitted.runId());
        RunClaimStore failingClaimStore = new RunClaimStore(jdbc, tx) {
            @Override
            public boolean reserveRuntimeCleanup(UUID runId, Duration delay) {
                throw new DataAccessResourceFailureException("injected cleanup handoff failure");
            }
        };
        ObjectProvider<RunClaimStore> failingProvider = new ObjectProvider<>() {
            @Override public RunClaimStore getObject() { return failingClaimStore; }
            @Override public RunClaimStore getObject(Object... args) { return failingClaimStore; }
            @Override public RunClaimStore getIfAvailable() { return failingClaimStore; }
            @Override public RunClaimStore getIfUnique() { return failingClaimStore; }
        };
        InternalRunWorkerService faultedWorker = new InternalRunWorkerService(
                reservationStore, jdbc, coordinatorProvider, coordinatorPropertiesProvider,
                failingProvider, terminalService, cancelFinalizer, runtimeCleanupService);

        InternalRunWorkerService.WakeHttpResult failedAck = faultedWorker.handleWake(wake);
        assertThat(failedAck.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(failedAck.outcome()).isEqualTo("CLEANUP_HANDOFF_RETRY");
        assertThat(runRow(admitted.runId()).get("runtime_cleanup_at")).isNull();

        // 3) 장애 회복 후 재전달 시 워커가 ACK 경계에서 runtime_cleanup_at을 멱등 복구하고 200 OK를 반환한다.
        HttpResponse<String> healed = postWake(wake, WORKER_TOKEN);
        assertThat(healed.statusCode()).isEqualTo(200);
        assertThat(runRow(admitted.runId()).get("runtime_cleanup_at")).isNotNull();
    }

    @Test
    @DisplayName("P1#5: 자산 삭제 유발 취소(ASSET_DELETING)도 사전 CANCEL_RUN wake 예약과 크래시 후 워커 확정을 따른다")
    void assetDeletionCancelReservesWakeAndConvergesAfterCrash() throws Exception {
        long user = newUser();
        String reqId = UUID.randomUUID().toString();
        brain.holdStream(reqId);
        RunAdmission runningRun = admit(user, reqId);
        RunWakePayload admitWake = queue.createCalls().get(queue.createCalls().size() - 1).payload();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HttpResponse<String>> runningWorker = pool.submit(() -> postWake(admitWake, WORKER_TOKEN));
            await(() -> "RUNNING".equals(runRow(runningRun.runId()).get("status")));

            brain.cancelAckState(runningRun.runId().toString(), "terminal");
            RunCancelResult result = cancelService.cancelForAssetDeletion(user, runningRun.runId());
            assertThat(result.status()).isEqualTo(PublicRunStatus.CANCELING);
            assertThat(runRow(runningRun.runId()).get("cancel_cause")).isEqualTo("asset_deleting");

            var lastCall = queue.createCalls().get(queue.createCalls().size() - 1);
            assertThat(lastCall.payload().operation()).isEqualTo(RunWakeOperation.CANCEL_RUN);
            assertThat(lastCall.payload().runId()).isEqualTo(runningRun.runId());
            assertThat(lastCall.delay()).isEqualTo(Duration.ofSeconds(1));

            // CANCELING 커밋 직후 크래시 시뮬레이션 → 재기동 뒤 워커가 CANCELED 확정
            coordinator.stop();
            cancelFinalizer.stop();
            try {
                brain.releaseStream(reqId);
            } finally {
                cancelFinalizer.start();
                coordinator.start();
            }
            runningWorker.get(15, TimeUnit.SECONDS);

            HttpResponse<String> confirmed = postWake("/internal/v1/worker/runs/cancel-finalize",
                    lastCall.payload(), WORKER_TOKEN);
            assertThat(confirmed.statusCode()).isEqualTo(200);
            assertThat(runRow(runningRun.runId()).get("status")).isEqualTo("CANCELED");
            assertThat(runRow(runningRun.runId()).get("cancel_cause")).isEqualTo("asset_deleting");
            assertThat(runRow(runningRun.runId()).get("runtime_cleanup_at")).isNotNull();
        } finally {
            brain.releaseStream(reqId);
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Slice A P2#1 + P2: 예약 잠금 55P03은 503(RunDispatchUnavailableException)으로 매핑되고, 만료 CLOSED 소진 후 복구된다")
    void lockTimeoutMapsTo503AndGenerationExhaustionRecoversAfterClosedWindowExpiry() {
        // 1) 55P03 SQLSTATE 매핑 검증
        RunDispatchReservationStore lockTimeoutStore = new RunDispatchReservationStore(jdbc, tx) {
            @Override
            public AcquireResult acquireOrReuse(RunWakeOperation operation, String bindingKey, long userId,
                    UUID candidateRunId, String requestFingerprint, String queuePath, Duration commitWindow,
                    int maxGenerations, int maxOpenPerUser) {
                throw new org.springframework.dao.CannotAcquireLockException(
                        "lock timeout", new java.sql.SQLException("canceling statement due to lock timeout", "55P03"));
            }
        };
        RunDispatchProperties props = new RunDispatchProperties(
                RunDispatchProperties.DispatchMode.CLOUD_TASKS,
                "projects/p/locations/asia-northeast3/queues/q",
                URI.create("https://cloudtasks.googleapis.com"),
                URI.create("https://api.example"),
                "https://api.example",
                "proovy-tasks-sa@p.iam.gserviceaccount.com",
                null,
                RunDispatchProperties.WorkerAuthMode.OIDC,
                null, null,
                Duration.ofSeconds(6), Duration.ofSeconds(4), Duration.ofSeconds(20),
                5, 4, Duration.ofSeconds(3), Duration.ofSeconds(300));
        RunWakeReservationCoordinator timeoutCoordinator = new RunWakeReservationCoordinator(props, lockTimeoutStore, queue);
        assertThatThrownBy(() -> timeoutCoordinator.reserveForAdmission(1L, "req-55p03", "f".repeat(64)))
                .isInstanceOf(RunDispatchUnavailableException.class);

        // 2) 큐 UNAVAILABLE 반복으로 maxGenerations(5) 소진 → 윈도우 내 6번째는 503 → 윈도우 만료 뒤 새 reservationId로 복구
        long user = newUser();
        String reqId = UUID.randomUUID().toString();
        String fp = "e".repeat(64);
        queue.scriptCreate(CreateOutcome.UNAVAILABLE, CreateOutcome.UNAVAILABLE, CreateOutcome.UNAVAILABLE,
                CreateOutcome.UNAVAILABLE, CreateOutcome.UNAVAILABLE);
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> wakeCoordinator.reserveForAdmission(user, reqId, fp))
                    .isInstanceOf(RunDispatchUnavailableException.class);
        }
        UUID exhaustedResId = queue.createCalls().get(0).payload().reservationId();
        assertThatThrownBy(() -> wakeCoordinator.reserveForAdmission(user, reqId, fp))
                .isInstanceOf(RunDispatchUnavailableException.class);

        // 이전 commit_expires_at 만료 후 큐 정상 회복 시 새 reservationId·새 taskName으로 복구(구 이름은 영구 불활성)
        jdbc.update("UPDATE run_dispatch_reservations SET commit_expires_at = clock_timestamp() - interval '1 second' WHERE reservation_id = ?",
                exhaustedResId);
        queue.scriptCreate(CreateOutcome.CREATED);
        var recovered = wakeCoordinator.reserveForAdmission(user, reqId, fp);
        assertThat(recovered.alreadyCommitted()).isFalse();
        assertThat(recovered.fence().reservationId()).isNotEqualTo(exhaustedResId);
        assertThat(recovered.fence().generation()).isEqualTo(1);
    }

    @Test
    @DisplayName("P1#6: 종료(stop)와 겹친 동시 wake는 무신호 실행으로 남지 않고 503·즉시 lease 만료로 정리된다")
    void concurrentWakeArrivingDuringCoordinatorStopReturns503AndExpiresLease() throws Exception {
        long user = newUser();
        String reqId = UUID.randomUUID().toString();
        brain.holdStream(reqId);
        RunAdmission admitted = admit(user, reqId);
        RunWakePayload wake = queue.createCalls().get(queue.createCalls().size() - 1).payload();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            coordinator.stop();
            // stop 직후 도착한 wake는 즉시 503을 반환하고 실행을 등록하지 않는다.
            HttpResponse<String> whileStopped = postWake("/internal/v1/worker/runs/execute", wake, WORKER_TOKEN);
            assertThat(whileStopped.statusCode()).isEqualTo(503);
            assertThat(coordinator.isExecuting(admitted.runId())).isFalse();
            assertThat(runRow(admitted.runId()).get("status")).isEqualTo("PENDING");
        } finally {
            coordinator.start();
            brain.releaseStream(reqId);
            pool.shutdownNow();
        }
        // 재기동 후 재전달 wake로 정상 완료
        assertThat(postWake("/internal/v1/worker/runs/execute", wake, WORKER_TOKEN).statusCode()).isEqualTo(200);
        assertThat(runRow(admitted.runId()).get("status")).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("Slice B3 P1#1: lease 만료 후 늦은 heartbeat가 소유권을 되살릴 수 없으며 만료 구 소유자의 Server 실패도 거부된다")
    void expiredLeaseOwnerBeforeTakeoverCannotWriteServerFailure() throws Exception {
        long user = newUser();
        String reqId = UUID.randomUUID().toString();
        RunAdmission admitted = admit(user, reqId);
        RunWakePayload wake = queue.createCalls().get(queue.createCalls().size() - 1).payload();

        String fence = "fence-exp-pre-" + UUID.randomUUID();
        var claim = claimStore.claimById(admitted.runId(), "worker-expired", fence,
                Duration.ofSeconds(30), Duration.ZERO, 2);
        assertThat(claim.outcome()).isEqualTo(RunClaimStore.ClaimByIdOutcome.CLAIMED);

        // lease만 만료시키고 아직 다른 워커가 인수하지 않은 상태(lease_owner는 여전히 "worker-expired")
        jdbc.update("UPDATE ai_runs SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE run_id = ?",
                admitted.runId());

        // 1) 만료 직후 구 소유자의 늦은 heartbeat를 먼저 시도해도 절대 lease를 되살릴 수 없다(false)
        assertThat(claimStore.heartbeat(claim.claim(), "worker-expired", Duration.ofSeconds(30))).isFalse();
        assertThat(jdbc.queryForObject(
                "SELECT lease_expires_at <= clock_timestamp() FROM ai_runs WHERE run_id = ?",
                Boolean.class, admitted.runId())).isTrue();

        // 2) 이어지는 구 소유자의 failByServer도 STALE_FENCE로 거부된다
        TerminalSettlement rejected = terminalService.failByServer(
                admitted.runId(), 1, fence, "worker-expired", RunFailureCode.PROVIDER_ERROR, true);
        assertThat(rejected.outcome()).isEqualTo(TerminalSettlement.Outcome.STALE_FENCE);
        assertThat(runRow(admitted.runId()).get("status")).isEqualTo("RUNNING");
        assertThat(runtimeCleanupService.hasDurableCleanupRecord(admitted.runId())).isFalse();

        // 3) 뒤따르는 wake가 동일 attempt·fence로 정상 인수해 COMPLETED로 수습한다
        HttpResponse<String> recovered = postWake(wake, WORKER_TOKEN);
        assertThat(recovered.statusCode()).isEqualTo(200);
        assertThat(runRow(admitted.runId()).get("status")).isEqualTo("COMPLETED");
        assertThat(runtimeCleanupService.hasDurableCleanupRecord(admitted.runId())).isTrue();
    }

    @Test
    @DisplayName("Slice B P1-b: 잠긴 PENDING run 행은 SKIP LOCKED로 즉시 건너뛰어 다른 Note의 전역 claim을 막지 않는다")
    void lockedPendingRunDoesNotBlockGlobalClaimForOtherNotes() throws Exception {
        RunAdmission runA = admit(newUser(), UUID.randomUUID().toString());
        RunAdmission runB = admit(newUser(), UUID.randomUUID().toString());

        CountDownLatch runALocked = new CountDownLatch(1);
        CountDownLatch releaseRunA = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = pool.submit(() -> tx.executeWithoutResult(status -> {
                jdbc.queryForList("SELECT run_id FROM ai_runs WHERE run_id = ? FOR UPDATE", UUID.class, runA.runId());
                runALocked.countDown();
                try {
                    releaseRunA.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(runALocked.await(5, TimeUnit.SECONDS)).isTrue();

            // runA가 잠겨 있는 동안 claimById(runA)는 전역 잠금을 붙잡고 대기하지 않고 즉시 NOT_CLAIMABLE 반환
            long startA = System.nanoTime();
            var resA = claimStore.claimById(runA.runId(), "w-a", "fence-a-" + UUID.randomUUID(),
                    Duration.ofSeconds(30), Duration.ZERO, 2);
            assertThat(resA.outcome()).isEqualTo(RunClaimStore.ClaimByIdOutcome.NOT_CLAIMABLE);
            assertThat(Duration.ofNanos(System.nanoTime() - startA)).isLessThan(Duration.ofMillis(400));

            // runA가 여전히 잠겨 있어도 다른 Note의 runB는 즉시 CLAIMED 성공
            long startB = System.nanoTime();
            var resB = claimStore.claimById(runB.runId(), "w-b", "fence-b-" + UUID.randomUUID(),
                    Duration.ofSeconds(30), Duration.ZERO, 2);
            assertThat(resB.outcome()).isEqualTo(RunClaimStore.ClaimByIdOutcome.CLAIMED);
            assertThat(Duration.ofNanos(System.nanoTime() - startB)).isLessThan(Duration.ofMillis(400));

            releaseRunA.countDown();
            holder.get(5, TimeUnit.SECONDS);

            // 슬롯 정리
            terminalService.failByServer(runB.runId(), 1, resB.claim().fenceToken(), "w-b",
                    RunFailureCode.INTERNAL_ERROR, true);
            terminalService.failByServer(runA.runId(), 0, null, RunFailureCode.INTERNAL_ERROR, true);
        } finally {
            releaseRunA.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void heartbeatWaitingOnUnchangedRowCannotRenewExpiredLease() throws Exception {
        UUID runId = admit(newUser(), UUID.randomUUID().toString()).runId();
        String fence = "fence-heartbeat-lock-" + UUID.randomUUID();
        var claim = claimStore.claimById(runId, "heartbeat-lock-owner", fence,
                Duration.ofSeconds(2), Duration.ZERO).orElseThrow();
        var locked = new CountDownLatch(1);
        var unlock = new CountDownLatch(1);
        var blockerPid = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> holder = pool.submit(() -> tx.executeWithoutResult(status -> {
                blockerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                jdbc.queryForList("SELECT run_id FROM ai_runs WHERE run_id = ? FOR UPDATE", UUID.class, runId);
                locked.countDown();
                try {
                    assertThat(unlock.await(8, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }));
            try {
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                Future<Boolean> heartbeat =
                        pool.submit(() -> claimStore.heartbeat(claim, "heartbeat-lock-owner", Duration.ofSeconds(30)));
                await(() -> blockedBy(blockerPid.get(), "%UPDATE ai_runs%SET heartbeat_at%"));
                assertThat(leaseLive(runId)).isTrue();
                await(() -> !leaseLive(runId));
                unlock.countDown();
                holder.get(5, TimeUnit.SECONDS);
                assertThat(heartbeat.get(5, TimeUnit.SECONDS)).isFalse();
                assertThat(claimStore.takeOverById(runId, "heartbeat-next-owner", Duration.ofSeconds(30))).isPresent();
            } finally {
                unlock.countDown();
                terminalService.failByServer(runId, 1, fence, RunFailureCode.INTERNAL_ERROR, true);
            }
        }
    }

    private boolean leaseLive(UUID runId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT lease_expires_at > clock_timestamp() FROM ai_runs WHERE run_id = ?",
                Boolean.class, runId));
    }

    @Test
    @DisplayName("Slice B3 P1#2: 활성 Note cascade 삭제는 deadline 전 이른 NOOP 완료를 차단하고, PROTECTED·지연 cleanup은 수동 /repair 없이 기존 영속 wake 및 2.39 API로 자동 완료된다")
    void noteDeleteCascadePreservesDurableCleanupOutboxAndConsumerDrainsBrainCleanup() throws Exception {
        // 1) attempt=1인 활성 RUNNING run을 Note hard-delete cascade로 삭제
        long user1 = newUser();
        RunAdmission claimedRun = admit(user1, UUID.randomUUID().toString());
        RunWakePayload claimedWake = queue.createCalls().get(queue.createCalls().size() - 1).payload();
        long noteId1 = ((Number) runRow(claimedRun.runId()).get("note_id")).longValue();
        String fence1 = "fence-del-" + UUID.randomUUID();
        assertThat(claimStore.claimById(claimedRun.runId(), "w-del", fence1,
                Duration.ofSeconds(30), Duration.ZERO, 2).outcome())
                .isEqualTo(RunClaimStore.ClaimByIdOutcome.CLAIMED);

        // Shorten only the test fixture's original run deadline before the real cascade.
        OffsetDateTime originalDeadline = tx.execute(status -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            return jdbc.queryForObject("""
                    UPDATE ai_runs SET request_deadline_at = clock_timestamp() + interval '4 seconds'
                    WHERE run_id = ? RETURNING request_deadline_at
                    """, OffsetDateTime.class, claimedRun.runId());
        });
        jdbc.update("DELETE FROM notes WHERE note_id = ?", noteId1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_runs WHERE run_id = ?",
                Long.class, claimedRun.runId())).isZero();

        // BEFORE DELETE 트리거가 source_terminal=FALSE + 불변 request_deadline_at + fence_token을 cascade 바깥에 보존
        Map<String, Object> outbox = jdbc.queryForMap(
                "SELECT source_terminal, attempt, fence_token, request_deadline_at, available_at, completed_at "
                        + "FROM run_runtime_cleanup_outbox WHERE run_id = ?", claimedRun.runId());
        assertThat(outbox.get("source_terminal")).isEqualTo(false);
        assertThat(outbox.get("attempt")).isEqualTo(1);
        assertThat(outbox.get("fence_token")).isEqualTo(fence1);
        assertThat(jdbc.queryForObject("SELECT request_deadline_at FROM run_runtime_cleanup_outbox WHERE run_id = ?",
                OffsetDateTime.class, claimedRun.runId())).isEqualTo(originalDeadline);
        assertThat(outbox.get("completed_at")).isNull();

        // request_deadline_at 전에는 Brain이 noop을 반환할 수 있는 상태라도 절대 /cleanup을 조기 호출하거나 완료 처리하지 않는다(503 재시도)
        brain.cleanupOutcome(claimedRun.runId().toString(), "noop");
        int cleanupCallsBefore = brain.cleanupCalls().size();
        HttpResponse<String> tooEarly = postWake(claimedWake, WORKER_TOKEN);
        assertThat(tooEarly.statusCode()).isEqualTo(503);
        assertThat(tooEarly.body()).contains("DELETED_CLEANUP_NOT_DUE_RETRY");
        assertThat(brain.cleanupCalls()).hasSize(cleanupCallsBefore);
        assertThat(runtimeCleanupService.hasPendingCleanupRecord(claimedRun.runId())).isTrue();

        await(() -> !reservationStore.currentDbWallClock().isBefore(originalDeadline.toInstant()));
        HttpResponse<String> absent = postWake(claimedWake, WORKER_TOKEN);
        assertThat(absent.statusCode()).isEqualTo(503);
        assertThat(absent.body()).contains("DELETED_CLEANUP_DEFERRED_RETRY");
        assertThat(brain.cleanupCalls()).hasSize(cleanupCallsBefore);
        assertThat(runtimeCleanupService.hasPendingCleanupRecord(claimedRun.runId())).isTrue();
        String runPath = "/internal/v1/runs/" + claimedRun.runId();
        assertThat(brain.retirementStatusCalls).anySatisfy(uri -> {
            assertThat(uri.getPath()).isEqualTo(runPath);
            assertThat(uri.getQuery()).contains("attempt=1", "fence_token=" + fence1);
        });

        brain.retirementTerminal(claimedRun.runId().toString(), 1, "different-fence");
        makeCleanupDue(claimedRun.runId());
        assertThat(postWake(claimedWake, WORKER_TOKEN).statusCode()).isEqualTo(503);
        assertThat(brain.cleanupCalls()).hasSize(cleanupCallsBefore);

        brain.retirementTerminal(claimedRun.runId().toString(), 1, fence1);
        brain.cleanupOutcome(claimedRun.runId().toString(), "protected");
        makeCleanupDue(claimedRun.runId());
        assertThat(postWake(claimedWake, WORKER_TOKEN).statusCode()).isEqualTo(503);
        assertThat(jdbc.queryForObject("""
                SELECT retired_terminal ->> 'fence_token'
                FROM run_runtime_cleanup_outbox WHERE run_id = ?
                """, String.class, claimedRun.runId())).isEqualTo(fence1);
        assertThat(brain.cleanupCalls()).hasSize(cleanupCallsBefore + 1);
        assertThat(postWake(claimedWake, WORKER_TOKEN).statusCode()).isEqualTo(503);
        assertThat(brain.cleanupCalls()).hasSize(cleanupCallsBefore + 1);

        // Brain may have cleaned the record after a response was lost. A durable terminal receipt
        // makes a subsequent NOOP safe and the same wake can ACK.
        brain.cleanupOutcome(claimedRun.runId().toString(), "noop");
        makeCleanupDue(claimedRun.runId());
        HttpResponse<String> completedWake = postWake(claimedWake, WORKER_TOKEN);
        assertThat(completedWake.statusCode()).isEqualTo(200);
        assertThat(completedWake.body()).contains("DELETED_CLEANUP_COMPLETED");
        assertThat(runtimeCleanupService.hasPendingCleanupRecord(claimedRun.runId())).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT retired_terminal IS NULL AND retired_terminal_stored_at IS NOT NULL
                FROM run_runtime_cleanup_outbox WHERE run_id = ?
                """, Boolean.class, claimedRun.runId())).isTrue();

        // 2) 정상 terminal run에서도 PROTECTED 시 영속 wake가 503을 유지하다 재전달로 완료되며,
        //    Task 2.39 MaintenanceJobRunner 통합용 유한 예산 API(drainDueCleanups(limit, deadline))도 미래 항목을 소비한다
        RunAdmission termRun = admit(newUser(), UUID.randomUUID().toString());
        RunWakePayload termWake = queue.createCalls().get(queue.createCalls().size() - 1).payload();
        brain.cleanupOutcome(termRun.runId().toString(), "protected");
        HttpResponse<String> termProtected = postWake(termWake, WORKER_TOKEN);
        assertThat(termProtected.statusCode()).isEqualTo(503);
        assertThat(termProtected.body()).contains("CLEANUP_DEFERRED_RETRY");
        assertThat(runRow(termRun.runId()).get("status")).isEqualTo("COMPLETED");
        assertThat(runtimeCleanupService.hasPendingCleanupRecord(termRun.runId())).isTrue();

        // 2.39 MaintenanceJobRunner 통합 소비자 API로 백오프 지난 행 자동 소비 검증
        brain.cleanupOutcome(termRun.runId().toString(), "cleaned");
        jdbc.update("UPDATE run_runtime_cleanup_outbox SET available_at = clock_timestamp() - interval '1 second' WHERE run_id = ?",
                termRun.runId());
        assertThat(runtimeCleanupService.drainDueCleanups(10, Instant.now().plusSeconds(5))).isGreaterThanOrEqualTo(1);
        assertThat(runtimeCleanupService.hasPendingCleanupRecord(termRun.runId())).isFalse();
        assertThat(postWake(termWake, WORKER_TOKEN).statusCode()).isEqualTo(200);

        // 3) attempt=0(PENDING) run은 Note 삭제 시 Brain cleanup outbox를 만들지 않고 200 DELETED_NO_CLEANUP ACK
        long user2 = newUser();
        RunAdmission pendingRun = admit(user2, UUID.randomUUID().toString());
        RunWakePayload pendingWake = queue.createCalls().get(queue.createCalls().size() - 1).payload();
        long noteId2 = ((Number) runRow(pendingRun.runId()).get("note_id")).longValue();
        jdbc.update("DELETE FROM notes WHERE note_id = ?", noteId2);
        assertThat(runtimeCleanupService.hasDurableCleanupRecord(pendingRun.runId())).isFalse();
        HttpResponse<String> pendingDeleted = postWake(pendingWake, WORKER_TOKEN);
        assertThat(pendingDeleted.statusCode()).isEqualTo(200);
        assertThat(pendingDeleted.body()).contains("DELETED_NO_CLEANUP");
    }

    @Test
    @DisplayName("Slice B P1-c 원자성: RunTerminalService 직접 호출 시 후속 쓰기 장애가 나면 상태·runtime_cleanup_at·outbox가 함께 롤백된다")
    void directTerminalSettlementWritesOutboxAtomicallyAndRollsBackAllOnDownstreamFailure() {
        long user = newUser();
        RunAdmission admitted = admit(user, UUID.randomUUID().toString());
        String fence = "fence-atom-" + UUID.randomUUID();
        assertThat(claimStore.claimById(admitted.runId(), "w-atom", fence,
                Duration.ofSeconds(30), Duration.ZERO, 2).outcome())
                .isEqualTo(RunClaimStore.ClaimByIdOutcome.CLAIMED);

        // assistant placeholder 상태를 미리 FAILED(종결)로 바꿔 writeFailure 안의 chat_messages UPDATE가 실패하게 주입
        UUID assistantMsgId = (UUID) runRow(admitted.runId()).get("assistant_message_id");
        jdbc.update("UPDATE chat_messages SET status = 'FAILED', completed_at = clock_timestamp() WHERE message_id = ?",
                assistantMsgId);

        assertThatThrownBy(() -> terminalService.failByServer(
                admitted.runId(), 1, fence, "w-atom", RunFailureCode.INTERNAL_ERROR, true))
                .isInstanceOf(IllegalStateException.class);

        // ai_runs.status, runtime_cleanup_at, run_runtime_cleanup_outbox 모두 롤백되어야 한다
        Map<String, Object> rolledBack = runRow(admitted.runId());
        assertThat(rolledBack.get("status")).isEqualTo("RUNNING");
        assertThat(rolledBack.get("runtime_cleanup_at")).isNull();
        assertThat(runtimeCleanupService.hasDurableCleanupRecord(admitted.runId())).isFalse();
        // 테스트 격리: 롤백된 run의 슬롯을 정리하기 위해 note 삭제로 정리
        jdbc.update("DELETE FROM notes WHERE note_id = ?", ((Number) rolledBack.get("note_id")).longValue());

        // 정상 placeholder가 열린 별도 run에 RunTerminalService를 직접 호출하면 워커 없이도 runtime_cleanup_at과 outbox가 한 트랜잭션으로 기록된다
        RunAdmission admitted2 = admit(newUser(), UUID.randomUUID().toString());
        String fence2 = "fence-atom2-" + UUID.randomUUID();
        assertThat(claimStore.claimById(admitted2.runId(), "w-atom2", fence2,
                Duration.ofSeconds(30), Duration.ZERO, 2).outcome())
                .isEqualTo(RunClaimStore.ClaimByIdOutcome.CLAIMED);
        TerminalSettlement settled = terminalService.failByServer(
                admitted2.runId(), 1, fence2, "w-atom2", RunFailureCode.INTERNAL_ERROR, true);
        assertThat(settled.outcome()).isEqualTo(TerminalSettlement.Outcome.COMMITTED);
        assertThat(runRow(admitted2.runId()).get("runtime_cleanup_at")).isNotNull();
        assertThat(runtimeCleanupService.hasDurableCleanupRecord(admitted2.runId())).isTrue();
    }

    @Test
    @DisplayName("Slice C P1#1 + P2#1: REQUIRES_NEW 예약은 외부 미커밋 트랜잭션 밖에서도 즉시 가시적이며, closeIfOpen 55P03은 원래 503/도메인 예외를 가리지 않는다")
    void requiresNewReservationVisibleOutsideOuterTxAndCloseIfOpen55P03PreservesOriginalError() throws Exception {
        // 1) 외부 트랜잭션이 커밋되기 전에도 REQUIRES_NEW로 생성된 OPEN 예약이 별도 세션에 즉시 보인다
        long user = newUser();
        String binding = "rn-req-" + UUID.randomUUID();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            tx.executeWithoutResult(status -> {
                var acquired = reservationStore.acquireOrReuse(
                        RunWakeOperation.ADMIT_RUN, binding, user, null, "d".repeat(64),
                        "projects/proovy-test/locations/asia-northeast3/queues/run-wake",
                        Duration.ofSeconds(15), 5, 4);
                assertThat(acquired.status()).isEqualTo(RunDispatchReservationStore.AcquireStatus.OPEN_READY);
                UUID resId = acquired.reservation().reservationId();
                // 외부 트랜잭션이 아직 열려 있는 동안 별도 스레드(별도 DB 세션)에서 조회 가능해야 한다
                try {
                    var visibleInOtherSession = pool.submit(() -> reservationStore.findById(resId))
                            .get(5, TimeUnit.SECONDS);
                    assertThat(visibleInOtherSession).isPresent();
                    assertThat(visibleInOtherSession.get().state()).isEqualTo(RunDispatchReservationStore.State.OPEN);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        } finally {
            pool.shutdownNow();
        }

        // 2) closeIfOpen에서 55P03이 발생해도 UNAVAILABLE의 원래 503(RunDispatchUnavailableException)과
        //    releaseUncommitted의 비예외 정리가 500으로 가려지지 않는다
        RunDispatchReservationStore closeTimeoutStore = new RunDispatchReservationStore(jdbc, tx) {
            @Override
            public void closeIfOpen(UUID reservationId, int expectedGeneration) {
                throw new org.springframework.dao.CannotAcquireLockException(
                        "close lock timeout",
                        new java.sql.SQLException("canceling statement due to lock timeout", "55P03"));
            }
        };
        RunDispatchProperties props = new RunDispatchProperties(
                RunDispatchProperties.DispatchMode.CLOUD_TASKS,
                "projects/p/locations/asia-northeast3/queues/q",
                URI.create("https://cloudtasks.googleapis.com"),
                URI.create("https://api.example"),
                "https://api.example",
                "proovy-tasks-sa@p.iam.gserviceaccount.com",
                null,
                RunDispatchProperties.WorkerAuthMode.OIDC,
                null, null,
                Duration.ofSeconds(6), Duration.ofSeconds(4), Duration.ofSeconds(20),
                5, 4, Duration.ofSeconds(3), Duration.ofSeconds(300));
        RunWakeReservationCoordinator coord = new RunWakeReservationCoordinator(props, closeTimeoutStore, queue);

        queue.scriptCreate(CreateOutcome.UNAVAILABLE);
        assertThatThrownBy(() -> coord.reserveForAdmission(newUser(), "close-55p03-" + UUID.randomUUID(), "c".repeat(64)))
                .isInstanceOf(RunDispatchUnavailableException.class);
        // releaseUncommitted 역시 55P03을 삼키고 호출자의 원래 도메인 예외를 보존한다
        coord.releaseUncommitted(new ReservationFence(UUID.randomUUID(), RunWakeOperation.ADMIT_RUN,
                UUID.randomUUID(), 1));
    }

    @Test
    @DisplayName("Slice C2 P1#1: claimById·takeOverById가 DB 잠금 대기 중 stop 신호를 받으면 늦은 RUNNING·takeover 쓰기를 커밋하지 않는다")
    void claimAndTakeOverRollbackWhenStoppedAfterWaitingOnDbLock() throws Exception {
        long user = newUser();
        RunAdmission admitted = admit(user, UUID.randomUUID().toString());
        UUID runId = admitted.runId();

        AtomicInteger blockerPid = new AtomicInteger();
        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean stopped = new java.util.concurrent.atomic.AtomicBoolean(false);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 1) 전역 claim advisory 잠금을 쥔 채로 claimById가 잠금 대기하도록 만든 뒤 stop 플래그를 켠다.
            Future<?> holder = pool.submit(() -> tx.executeWithoutResult(status -> {
                blockerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('proovy:run:global-claim-slot', 0))",
                        rs -> null);
                lockHeld.countDown();
                try {
                    releaseLock.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(lockHeld.await(5, TimeUnit.SECONDS)).isTrue();

            Future<RunClaimStore.ClaimByIdResult> claimFuture = pool.submit(() -> claimStore.claimById(
                    runId, "w-stop-race", "fence-stop-" + UUID.randomUUID(),
                    Duration.ofSeconds(30), Duration.ZERO, 4,
                    stopped::get, Duration.ofSeconds(5)));
            // claim 트랜잭션이 advisory lock 대기에 들어간 뒤 stop 신호를 켜고 잠금을 해제한다.
            await(() -> blockedBy(blockerPid.get(), "%pg_advisory_xact_lock%proovy:run:global-claim-slot%"));
            stopped.set(true);
            releaseLock.countDown();

            RunClaimStore.ClaimByIdResult claimResult = claimFuture.get(5, TimeUnit.SECONDS);
            holder.get(5, TimeUnit.SECONDS);
            assertThat(claimResult.outcome()).isEqualTo(RunClaimStore.ClaimByIdOutcome.STOPPING);
            // 늦은 RUNNING 커밋 0회: 행은 여전히 PENDING, attempt=0, lease_owner=NULL
            Map<String, Object> afterClaim = runRow(runId);
            assertThat(afterClaim.get("status")).isEqualTo("PENDING");
            assertThat(afterClaim.get("attempt")).isEqualTo(0);
            assertThat(afterClaim.get("lease_owner")).isNull();

            String origFence = "fence-stale-" + UUID.randomUUID();
            assertThat(claimStore.claimById(runId, "w-orig", origFence, Duration.ofSeconds(30), Duration.ZERO, 4)
                    .outcome()).isEqualTo(RunClaimStore.ClaimByIdOutcome.CLAIMED);
            jdbc.update("UPDATE ai_runs SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE run_id = ?",
                    runId);
            stopped.set(false);
            var tableLocked = new CountDownLatch(1);
            var releaseTable = new CountDownLatch(1);
            Future<?> tableHolder = pool.submit(() -> tx.executeWithoutResult(status -> {
                blockerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                jdbc.execute("LOCK TABLE ai_runs IN EXCLUSIVE MODE");
                tableLocked.countDown();
                try {
                    assertThat(releaseTable.await(8, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }));
            try {
                assertThat(tableLocked.await(5, TimeUnit.SECONDS)).isTrue();
                var takeover = pool.submit(() -> claimStore.takeOverById(runId, "w-stop-takeover",
                        Duration.ofSeconds(30), stopped::get, Duration.ofSeconds(5)));
                await(() -> blockedBy(blockerPid.get(), "%WITH picked AS%UPDATE ai_runs%recovery_count%"));
                stopped.set(true);
                releaseTable.countDown();
                assertThat(takeover.get(5, TimeUnit.SECONDS)).isEmpty();
            } finally {
                releaseTable.countDown();
            }
            tableHolder.get(5, TimeUnit.SECONDS);
            Map<String, Object> afterTakeOver = runRow(runId);
            assertThat(afterTakeOver.get("lease_owner")).isEqualTo("w-orig");
            assertThat(afterTakeOver.get("recovery_count")).isEqualTo(0);
            // 다른 테스트에 활성 전역 슬롯을 남기지 않도록 정리한다.
            jdbc.update("UPDATE ai_runs SET lease_expires_at = clock_timestamp() + interval '30 seconds' WHERE run_id = ?",
                    runId);
            terminalService.failByServer(runId, 1, origFence, "w-orig", RunFailureCode.INTERNAL_ERROR, true);
        } finally {
            releaseLock.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void drainBudgetCoversStalledHttpAndTheRowCanBeRetried() {
        UUID runId = UUID.randomUUID();
        jdbc.update("INSERT INTO run_runtime_cleanup_outbox (run_id, available_at) VALUES (?, 'epoch')", runId);
        var release = brain.holdCleanup(runId.toString());
        try {
            assertThat(runtimeCleanupService.drainDueCleanups(100, Instant.now().minusSeconds(1))).isZero();
            assertThat(brain.cleanupCalls()).doesNotContain(runId.toString());

            Instant started = Instant.now();
            assertThat(runtimeCleanupService.drainDueCleanups(100, started.plusMillis(900))).isZero();
            assertThat(Duration.between(started, Instant.now())).isLessThan(Duration.ofSeconds(2));
            assertThat(brain.cleanupCalls()).contains(runId.toString());
            assertThat(runtimeCleanupService.hasPendingCleanupRecord(runId)).isTrue();
        } finally {
            release.countDown();
        }
        assertThat(runtimeCleanupService.drainDueCleanups(100, Instant.now().plusSeconds(5))).isPositive();
        assertThat(runtimeCleanupService.hasPendingCleanupRecord(runId)).isFalse();
    }

    @Test
    void drainBudgetCoversPostgresLockContention() throws Exception {
        var release = new CountDownLatch(1);
        var locked = new CountDownLatch(1);
        var blockerPid = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> holder = pool.submit(() -> tx.executeWithoutResult(status -> {
                blockerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                jdbc.execute("LOCK TABLE run_runtime_cleanup_outbox IN ACCESS EXCLUSIVE MODE");
                locked.countDown();
                try {
                    assertThat(release.await(8, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }));
            try {
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                Future<Integer> expired = pool.submit(
                        () -> runtimeCleanupService.drainDueCleanups(10, Instant.now().minusSeconds(1)));
                assertThat(expired.get(1, TimeUnit.SECONDS)).isZero();
                Instant started = Instant.now();
                Future<Integer> drain = pool.submit(
                        () -> runtimeCleanupService.drainDueCleanups(10, started.plusMillis(900)));
                await(() -> blockedBy(blockerPid.get(), "%INSERT INTO run_runtime_cleanup_outbox%"));
                assertThat(drain.get(2, TimeUnit.SECONDS)).isZero();
                assertThat(Duration.between(started, Instant.now())).isLessThan(Duration.ofSeconds(2));
                assertThat(holder.isDone()).isFalse();
            } finally {
                release.countDown();
            }
            holder.get(5, TimeUnit.SECONDS);
        }
    }

    private void makeCleanupDue(UUID runId) {
        jdbc.update("UPDATE run_runtime_cleanup_outbox SET available_at = clock_timestamp() WHERE run_id = ?", runId);
    }

    private boolean blockedBy(int blockerPid, String queryPattern) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM pg_stat_activity
                    WHERE ? = ANY(pg_blocking_pids(pid))
                      AND wait_event_type = 'Lock'
                      AND query ILIKE ?
                )
                """, Boolean.class, blockerPid, queryPattern));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private HttpResponse<String> postWake(RunWakePayload payload, String bearerToken) throws Exception {
        return postWake("/internal/v1/worker/runs/execute", payload, bearerToken);
    }

    private HttpResponse<String> postWake(String path, RunWakePayload payload, String bearerToken) throws Exception {
        String json = mapper.writeValueAsString(payload);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private RunAdmission admit(long user, String requestId) {
        ObjectNode body = mapper.createObjectNode();
        body.put("requestId", requestId);
        body.put("text", "2차 방정식을 풀어줘 " + requestId);
        return admission.admit(user, body);
    }

    private long newUser() {
        return newUserWithCredits(DAILY_CREDITS);
    }

    private long newUserWithCredits(long dailyCredits) {
        String key = UUID.randomUUID().toString();
        long user = jdbc.queryForObject("""
                INSERT INTO users (nickname, provider, provider_user_id, email, created_at, updated_at)
                VALUES ('t238', 'KAKAO', ?, ?, now(), now()) RETURNING user_id
                """, Long.class, key, key + "@example.test");
        jdbc.update("""
                INSERT INTO credit_balance (user_id, daily_free_credit, daily_free_limit, daily_expires_at, free_credit,
                                            paid_credit, created_at, updated_at)
                VALUES (?, ?, ?, now() + interval '1 day', 0, 0, now(), now())
                """, user, dailyCredits, Math.max(dailyCredits, DAILY_CREDITS));
        return user;
    }

    private Map<String, Object> runRow(UUID runId) {
        return jdbc.queryForMap("SELECT * FROM ai_runs WHERE run_id = ?", runId);
    }

    private long credits(long user) {
        return jdbc.queryForObject("SELECT daily_free_credit + free_credit + paid_credit FROM credit_balance "
                + "WHERE user_id = ?", Long.class, user);
    }

    private static void await(BooleanSupplier condition) {
        Instant until = Instant.now().plus(WAIT);
        while (!condition.getAsBoolean()) {
            if (Instant.now().isAfter(until)) {
                throw new AssertionError("condition not met within " + WAIT);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
}
