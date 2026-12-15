package com.proovy.global.infra.brain;

import com.fasterxml.jackson.databind.JsonNode;
import com.proovy.domain.run.brain.InternalRunContractViolation;
import com.proovy.domain.run.brain.InternalRunRequest;
import com.proovy.domain.run.brain.InternalRunWire;
import com.proovy.domain.run.brain.RunCancelAck;
import com.proovy.domain.run.brain.RunCancelRequest;
import com.proovy.domain.run.brain.RunDecisions;
import com.proovy.domain.run.brain.RunOperation;
import com.proovy.domain.run.brain.RunRecordState;
import com.proovy.domain.run.brain.RunStatusQuery;
import com.proovy.domain.run.brain.RunStatusResponse;
import com.proovy.domain.run.brain.RuntimeCleanupRequest;
import com.proovy.domain.run.brain.RuntimeCleanupResponse;
import com.proovy.domain.run.brain.SourceEvent;
import com.proovy.domain.run.contract.BrowserRunContract;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.PrematureCloseException;

/**
 * Brain 내부 실행 API(internal-run-v1) client. 1.78·1.80·1.81·1.83이 이 경계로 Brain을 호출한다.
 * <ul>
 *   <li>{@link #stream}: {@code POST /internal/v1/runs/{run_id}/stream}. brain-source-v1 event를 순서대로 내보내고
 *       terminal({@code run.completed}·{@code run.failed})을 낸 뒤 끝난다. terminal 없이 끝나면
 *       {@link BrainFailureKind#STREAM_ENDED_WITHOUT_TERMINAL}. 구독을 취소하면 연결을 닫는다(Brain 실행은
 *       취소되지 않는다 — 실행 취소는 {@link #cancel}).</li>
 *   <li>{@link #status}: {@code GET /internal/v1/runs/{run_id}} 관찰 전용. 본문이 없고 실행을 시작하지 않는다.</li>
 *   <li>{@link #cancel}·{@link #cleanup}: 현재 fence 취소, terminal 저장 확인 뒤 runtime 정리.</li>
 * </ul>
 * 공통 규칙:
 * <ul>
 *   <li>서비스 인증 header 하나만 보낸다. 사용자 JWT·쿠키·브라우저 header를 전달할 경로가 없다.</li>
 *   <li>재시도·redirect 추적·새 run 생성을 하지 않는다. 실패는 {@link BrainCallException#kind()}로 구별해 넘긴다.</li>
 *   <li>stream 구독 진입·credential 발급·HTTP POST 시작은 요청의 고정 {@code request_deadline_at}을 엄격히 지킨다
 *       (deadline 이후에는 새 POST를 보내지 않는다). {@code stream-deadline-grace}는 이미 연 스트림의 frame 수신·정리
 *       한도에만 적용한다. deadline 이후 저장 terminal 회수는 실행 시작이 불가능한 관찰 전용 {@link #status}로 수행한다.
 *       (grace 안에서 회수한 terminal도 deadline 이후면 terminal 확정(1.82)이 {@code DEADLINE_PASSED}로 버리고 run은
 *       timeout 실패로 끝난다 — deadline은 도착 시각 기준 절대값, 사용자 결정).</li>
 *   <li>오류에는 본문·token·grant·URL을 담지 않는다.</li>
 * </ul>
 */
public class BrainRunClient {

    private static final String RUNS = "/internal/v1/runs/{runId}";
    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE =
            new ParameterizedTypeReference<>() {
            };

    private record StreamSend(Instant deadline, Sinks.One<Boolean> sent) {
    }

    private final WebClient webClient;
    private final BrainServiceCredentials credentials;
    private final BrainClientProperties properties;
    private final Clock clock;

    public BrainRunClient(BrainClientProperties properties, BrainServiceCredentials credentials, Clock clock) {
        this(properties, credentials, clock, HttpClient.create());
    }

    BrainRunClient(BrainClientProperties properties, BrainServiceCredentials credentials, Clock clock,
                   HttpClient transport) {
        this.properties = properties;
        this.credentials = credentials;
        this.clock = clock;
        HttpClient httpClient = transport
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(properties.connectTimeout().toMillis()))
                .followRedirect(false)
                .disableRetry(true)
                .doOnRequest((outbound, connection) -> {
                    StreamSend send = outbound.currentContextView().getOrDefault(StreamSend.class, null);
                    if (send != null && !clock.instant().isBefore(send.deadline())) {
                        throw BrainCallException.of(RunOperation.STREAM, BrainFailureKind.DEADLINE_EXCEEDED);
                    }
                })
                .doAfterRequest((outbound, connection) -> {
                    StreamSend send = outbound.currentContextView().getOrDefault(StreamSend.class, null);
                    if (send != null) {
                        send.sent().tryEmitValue(true);
                    }
                });
        int maxBytes = Math.toIntExact(properties.maxResponseSize().toBytes());
        this.webClient = WebClient.builder()
                .baseUrl(properties.baseUrl().toString())
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .exchangeStrategies(ExchangeStrategies.builder()
                        .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(maxBytes))
                        .build())
                .build();
    }

    /**
     * 실행을 등록(또는 같은 fingerprint면 기존 실행에 합류·저장 terminal 재전달)하고 source event를 받는다.
     * 같은 run의 재전달은 {@link InternalRunRequest#forRetry}로 만든 요청으로만 한다.
     * 구독 진입·credential 발급·HTTP POST 시작은 모두 요청의 고정 {@code request_deadline_at} 이전으로 제한하며,
     * deadline 이후에는 새 POST를 시작하지 않는다. 이미 연 스트림의 첫 응답/frame 대기({@code stream-first-frame-timeout})와
     * 후속 공백({@code stream-idle-timeout})은 {@code request_deadline_at + stream-deadline-grace}를 넘지 않는다.
     */
    public Flux<SourceEvent> stream(InternalRunRequest request) {
        RunOperation operation = RunOperation.STREAM;
        Instant requestDeadline = request.executionOptions().requestDeadlineAt().toInstant();
        Instant streamBound = requestDeadline.plus(properties.streamDeadlineGrace());
        byte[] body = InternalRunWire.write(request);
        return Flux.defer(() -> {
            // 신규 구독 진입·credential 발급·HTTP POST 시작은 고정 request_deadline_at을 무조건 준수한다.
            // streamDeadlineGrace는 이미 연 스트림의 frame 수신 한도에만 적용한다(deadline 이후 회수는 status() 전용).
            if (!clock.instant().isBefore(requestDeadline)) {
                return Flux.error(BrainCallException.of(operation, BrainFailureKind.DEADLINE_EXCEEDED));
            }
            AtomicBoolean terminal = new AtomicBoolean();
            AtomicBoolean boundCapped = new AtomicBoolean();
            return bearer(operation, requestDeadline, boundCapped)
                    .flatMapMany(token -> {
                        if (!clock.instant().isBefore(requestDeadline)) {
                            return Flux.error(BrainCallException.of(operation, BrainFailureKind.DEADLINE_EXCEEDED));
                        }
                        StreamSend send = new StreamSend(requestDeadline, Sinks.one());
                        return webClient.post()
                                .uri(RUNS + "/stream", request.runId())
                                .headers(headers -> serviceHeaders(headers, token, MediaType.TEXT_EVENT_STREAM))
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(body)
                                .exchangeToFlux(response -> response.statusCode().value() == 200
                                        ? sseBody(response)
                                        : BrainRunClient.<ServerSentEvent<String>>failure(operation, response).flux())
                                .contextWrite(context -> context.put(StreamSend.class, send))
                                .timeout(Mono.defer(() -> Mono.firstWithSignal(
                                                timeoutOrDeadline(properties.streamFirstFrameTimeout(),
                                                        streamBound, boundCapped),
                                                awaitStreamSend(send))),
                                        frame -> timeoutOrDeadline(properties.streamIdleTimeout(), streamBound, boundCapped))
                                .onErrorMap(error -> mapError(operation, error, streamBound, boundCapped.get()));
                    })
                    .concatMap(frame -> parseFrame(frame, request.runId()))
                    .takeUntil(SourceEvent::isTerminal)
                    .doOnNext(event -> {
                        if (event.isTerminal()) {
                            terminal.set(true);
                        }
                    })
                    .concatWith(Mono.defer(() -> terminal.get()
                            ? Mono.empty()
                            : Mono.error(BrainCallException.of(operation,
                                    BrainFailureKind.STREAM_ENDED_WITHOUT_TERMINAL))));
        });
    }

    private Mono<Long> awaitStreamSend(StreamSend send) {
        Duration remaining = Duration.between(clock.instant(), send.deadline());
        return send.sent().asMono()
                .timeout(remaining.isNegative() ? Duration.ZERO : remaining,
                        Mono.error(BrainCallException.of(RunOperation.STREAM, BrainFailureKind.DEADLINE_EXCEEDED)))
                .then(Mono.never());
    }

    /** record 상태와 저장 terminal 조회. 관찰 전용이다(일반 {@code request-timeout} 적용). */
    public Mono<RunStatusResponse> status(RunStatusQuery query) {
        return status(query, properties.requestTimeout(), null);
    }

    /** 고정 deadline 상한 안에서 일반 status 조회({@code request-timeout})를 수행한다. */
    public Mono<RunStatusResponse> status(RunStatusQuery query, Instant deadline) {
        return status(query, properties.requestTimeout(), deadline);
    }

    /** cold Brain 기동 여유({@code first-status-timeout})를 적용한 첫 status 조회. 관찰 전용이다. */
    public Mono<RunStatusResponse> firstStatus(RunStatusQuery query) {
        return status(query, properties.firstStatusTimeout(), null);
    }

    /** cold Brain 기동 여유({@code first-status-timeout})를 적용하되 고정 deadline을 넘지 않는 첫 status 조회. */
    public Mono<RunStatusResponse> firstStatus(RunStatusQuery query, Instant deadline) {
        return status(query, properties.firstStatusTimeout(), deadline);
    }

    private Mono<RunStatusResponse> status(RunStatusQuery query, Duration timeout, Instant deadline) {
        RunOperation operation = RunOperation.STATUS;
        return Mono.defer(() -> {
            Instant startedAt = clock.instant();
            if (deadline != null && !startedAt.isBefore(deadline)) {
                return Mono.error(BrainCallException.of(operation, BrainFailureKind.DEADLINE_EXCEEDED));
            }
            // credential 발급과 HTTP status 요청이 단일 호출 예산 min(timeout, remainingToDeadline)을 공유한다.
            Instant callCap = startedAt.plus(timeout);
            boolean deadlineDriven = deadline != null && !callCap.isBefore(deadline);
            Instant effectiveBound = deadlineDriven ? deadline : callCap;
            AtomicBoolean boundCapped = new AtomicBoolean();
            return bearer(operation, effectiveBound, boundCapped, deadlineDriven)
                    .flatMap(token -> {
                        Duration remaining = Duration.between(clock.instant(), effectiveBound);
                        if (remaining.isZero() || remaining.isNegative()) {
                            return Mono.error(BrainCallException.of(operation,
                                    deadlineDriven ? BrainFailureKind.DEADLINE_EXCEEDED : BrainFailureKind.TIMEOUT));
                        }
                        return webClient.get()
                                .uri(builder -> builder.path(RUNS)
                                        .queryParam("attempt", query.attempt())
                                        .queryParam("fence_token", "{fence}")
                                        .build(query.runId(), query.fenceToken()))
                                .headers(headers -> serviceHeaders(headers, token, MediaType.APPLICATION_JSON))
                                .exchangeToMono(response -> json(operation, response, RunStatusResponse.class))
                                .timeout(Mono.defer(() -> timeoutOrDeadline(remaining, deadline, boundCapped)))
                                .onErrorMap(error -> mapError(operation, error, deadline,
                                        deadlineDriven && boundCapped.get()));
                    })
                    .flatMap(response -> sameRun(operation, response.runId(), query.runId(), response));
        });
    }

    /** 현재 fence의 명시적 취소. 정리는 Brain에서 계속되고 결과는 {@link #status}로 확인한다. */
    public Mono<RunCancelAck> cancel(RunCancelRequest request) {
        RunOperation operation = RunOperation.CANCEL;
        return postJson(operation, RUNS + "/cancel", request.runId(), request, RunCancelAck.class)
                .flatMap(response -> sameRun(operation, response.runId(), request.runId(), response));
    }

    /** terminal을 제품 DB에 저장한 뒤에만 부른다. 이 호출이 저장 확인으로 기록된다. */
    public Mono<RuntimeCleanupResponse> cleanup(RuntimeCleanupRequest request) {
        RunOperation operation = RunOperation.CLEANUP;
        return postJson(operation, RUNS + "/cleanup", request.runId(), request, RuntimeCleanupResponse.class)
                .flatMap(response -> sameRun(operation, response.runId(), request.runId(), response));
    }

    private <T> Mono<T> postJson(RunOperation operation, String path, String runId, Object message, Class<T> type) {
        byte[] body = InternalRunWire.write(message);
        return bearer(operation)
                .flatMap(token -> webClient.post()
                        .uri(path, runId)
                        .headers(headers -> serviceHeaders(headers, token, MediaType.APPLICATION_JSON))
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(body)
                        .exchangeToMono(response -> json(operation, response, type))
                        .timeout(properties.requestTimeout())
                        .onErrorMap(error -> mapError(operation, error, null)));
    }

    /**
     * credential 발급은 request-timeout 안에서, 그리고 고정 deadline/bound가 있으면 남은 시간 안에서 끝나야 한다.
     * deadline 소진으로 끊겼으면 DEADLINE_EXCEEDED, 그 밖의 발급 실패·초과는 요청을 보내기 전의 CREDENTIALS_UNAVAILABLE이다.
     */
    private Mono<String> bearer(RunOperation operation) {
        return bearer(operation, null, null, false);
    }

    private Mono<String> bearer(RunOperation operation, Instant bound, AtomicBoolean boundCapped) {
        return bearer(operation, bound, boundCapped, bound != null);
    }

    private Mono<String> bearer(RunOperation operation, Instant bound, AtomicBoolean boundCapped,
                                boolean boundIsDeadline) {
        return Mono.defer(() -> {
            Duration limit = properties.requestTimeout();
            boolean capped = false;
            if (bound != null) {
                Duration remaining = Duration.between(clock.instant(), bound);
                if (remaining.isZero() || remaining.isNegative()) {
                    if (boundCapped != null) {
                        boundCapped.set(true);
                    }
                    return Mono.error(BrainCallException.of(operation,
                            boundIsDeadline ? BrainFailureKind.DEADLINE_EXCEEDED : BrainFailureKind.CREDENTIALS_UNAVAILABLE));
                }
                if (remaining.compareTo(limit) < 0) {
                    limit = remaining;
                    capped = true;
                }
            }
            final boolean deadlineCapped = capped && boundIsDeadline;
            if (boundCapped != null) {
                boundCapped.set(deadlineCapped);
            }
            return Mono.fromCallable(credentials::bearerToken)
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(limit)
                    .onErrorMap(error -> {
                        if (error instanceof BrainCallException) {
                            return error;
                        }
                        if (error instanceof TimeoutException && boundIsDeadline && bound != null
                                && (deadlineCapped || !clock.instant().isBefore(bound))) {
                            return BrainCallException.of(operation, BrainFailureKind.DEADLINE_EXCEEDED);
                        }
                        return BrainCallException.of(operation, BrainFailureKind.CREDENTIALS_UNAVAILABLE);
                    });
        });
    }

    private static void serviceHeaders(HttpHeaders headers, String token, MediaType accept) {
        headers.setBearerAuth(token);
        headers.setAccept(List.of(accept));
    }

    private static Flux<ServerSentEvent<String>> sseBody(ClientResponse response) {
        MediaType type = response.headers().contentType().orElse(null);
        if (type == null || !MediaType.TEXT_EVENT_STREAM.isCompatibleWith(type)) {
            return response.releaseBody().thenMany(Flux.error(
                    BrainCallException.of(RunOperation.STREAM, BrainFailureKind.MALFORMED_SOURCE, 200)));
        }
        return response.bodyToFlux(SSE);
    }

    private Mono<Long> timeoutOrDeadline(Duration timeout, Instant bound, AtomicBoolean boundCapped) {
        if (bound == null) {
            boundCapped.set(false);
            return Mono.delay(timeout);
        }
        Duration remaining = Duration.between(clock.instant(), bound);
        if (remaining.isZero() || remaining.isNegative()) {
            boundCapped.set(true);
            return Mono.delay(Duration.ZERO);
        }
        if (remaining.compareTo(timeout) < 0) {
            boundCapped.set(true);
            return Mono.delay(remaining);
        }
        boundCapped.set(false);
        return Mono.delay(timeout);
    }

    /** keep-alive comment는 idle 상한만 갱신하고 버린다. 그 밖의 frame은 event 이름과 data가 모두 있어야 한다. */
    private static Flux<SourceEvent> parseFrame(ServerSentEvent<String> frame, String runId) {
        if (frame.event() == null && frame.data() == null) {
            return Flux.empty();
        }
        SourceEvent event;
        try {
            if (frame.event() == null || frame.data() == null) {
                throw new InternalRunContractViolation("frame needs event and data");
            }
            event = InternalRunWire.read(frame.data(), SourceEvent.class);
        } catch (InternalRunContractViolation violation) {
            return Flux.error(BrainCallException.of(RunOperation.STREAM, BrainFailureKind.MALFORMED_SOURCE, 200));
        }
        if (!frame.event().equals(event.type().wireValue()) || !event.runId().equals(runId)) {
            return Flux.error(BrainCallException.of(RunOperation.STREAM, BrainFailureKind.MALFORMED_SOURCE, 200));
        }
        return Flux.just(event);
    }

    private static <T> Mono<T> json(RunOperation operation, ClientResponse response, Class<T> type) {
        if (response.statusCode().value() != 200) {
            return failure(operation, response);
        }
        return response.bodyToMono(byte[].class)
                .switchIfEmpty(Mono.error(() -> BrainCallException.of(operation,
                        BrainFailureKind.MALFORMED_RESPONSE, 200)))
                .map(bytes -> {
                    try {
                        return InternalRunWire.read(bytes, type);
                    } catch (InternalRunContractViolation violation) {
                        throw BrainCallException.of(operation, BrainFailureKind.MALFORMED_RESPONSE, 200);
                    }
                });
    }

    private static <T> Mono<T> sameRun(RunOperation operation, String actual, String expected, T response) {
        return actual.equals(expected)
                ? Mono.just(response)
                : Mono.error(BrainCallException.of(operation, BrainFailureKind.MALFORMED_RESPONSE, 200));
    }

    /** 오류 응답 본문에서 allowlist 값(error·reason·state·existing_run_id)만 읽는다. */
    private static <T> Mono<T> failure(RunOperation operation, ClientResponse response) {
        int status = response.statusCode().value();
        return response.bodyToMono(String.class)
                .map(body -> classify(operation, status, safeTree(body)))
                .onErrorResume(error -> Mono.just(classify(operation, status, null)))
                .defaultIfEmpty(classify(operation, status, null))
                .flatMap(error -> Mono.<T>error(error));
    }

    static BrainCallException classify(RunOperation operation, int status, JsonNode body) {
        String reason = text(body, "reason");
        return switch (status) {
            case 400 -> BrainCallException.of(operation, BrainFailureKind.INVALID_REQUEST, status);
            case 401, 403 -> BrainCallException.of(operation, BrainFailureKind.AUTH_REJECTED, status);
            case 413 -> BrainCallException.of(operation, BrainFailureKind.REQUEST_TOO_LARGE, status);
            case 409 -> {
                if (RunDecisions.REQUEST_ID_BOUND_TO_OTHER_RUN.equals(reason)) {
                    String existing = text(body, "existing_run_id");
                    yield new BrainCallException(operation, BrainFailureKind.REQUEST_ID_BOUND_TO_OTHER_RUN, status,
                            null, BrowserRunContract.isOpaqueId(existing) ? existing : null);
                }
                yield new BrainCallException(operation, BrainFailureKind.RUN_CONFLICT, status,
                        recordState(text(body, "state")), null);
            }
            // 429는 Cloud Run 앞단의 instance·동시성 상한 거부다. Brain record가 생기기 전이라 capacity와 같게 다룬다.
            case 429 -> BrainCallException.of(operation, BrainFailureKind.CAPACITY, status);
            case 503 -> BrainCallException.of(operation,
                    "capacity".equals(reason) ? BrainFailureKind.CAPACITY : BrainFailureKind.UNAVAILABLE, status);
            default -> BrainCallException.of(operation, status >= 500
                    ? BrainFailureKind.UNAVAILABLE : BrainFailureKind.UNEXPECTED_STATUS, status);
        };
    }

    Throwable mapError(RunOperation operation, Throwable error, Instant bound) {
        return mapError(operation, error, bound, false);
    }

    private Throwable mapError(RunOperation operation, Throwable error, Instant bound, boolean boundCapped) {
        if (error instanceof BrainCallException) {
            return error;
        }
        Function<BrainFailureKind, Throwable> as = kind -> BrainCallException.of(operation, kind);
        if (error instanceof TimeoutException) {
            return as.apply(bound != null && (boundCapped || !clock.instant().isBefore(bound))
                    ? BrainFailureKind.DEADLINE_EXCEEDED : BrainFailureKind.TIMEOUT);
        }
        if (error instanceof DataBufferLimitException || error.getCause() instanceof DataBufferLimitException
                || error instanceof InternalRunContractViolation) {
            return as.apply(operation == RunOperation.STREAM
                    ? BrainFailureKind.MALFORMED_SOURCE : BrainFailureKind.MALFORMED_RESPONSE);
        }
        if (error instanceof WebClientRequestException request) {
            Throwable cause = request.getCause();
            if (cause instanceof BrainCallException) {
                return cause;
            }
            return as.apply(cause instanceof ConnectException || cause instanceof ConnectTimeoutException
                    || cause instanceof UnknownHostException
                    ? BrainFailureKind.CONNECT_FAILED : BrainFailureKind.TRANSPORT_LOST);
        }
        if (error instanceof PrematureCloseException || error instanceof IOException
                || error instanceof WebClientResponseException
                || error.getCause() instanceof PrematureCloseException || error.getCause() instanceof IOException) {
            return as.apply(BrainFailureKind.TRANSPORT_LOST);
        }
        // 분류하지 못한 예외(codec·pool 등)도 kind로 감싸고 원래 message·cause(URL·fence_token이 들어갈 수 있다)는 버린다.
        // 요청이 닿았는지 알 수 없으므로 status 조회로 수습하는 TRANSPORT_LOST로 둔다.
        return as.apply(BrainFailureKind.TRANSPORT_LOST);
    }

    private static JsonNode safeTree(String body) {
        try {
            return InternalRunWire.readTree(body);
        } catch (InternalRunContractViolation malformed) {
            return null;
        }
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body == null ? null : body.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private static RunRecordState recordState(String value) {
        for (RunRecordState state : RunRecordState.values()) {
            if (state.wireValue().equals(value)) {
                return state;
            }
        }
        return null;
    }
}
