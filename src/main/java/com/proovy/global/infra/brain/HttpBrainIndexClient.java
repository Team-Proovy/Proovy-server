package com.proovy.global.infra.brain;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.ChannelOption;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.PrematureCloseException;

/**
 * Brain {@code internal-index-v1} WebClient 구현.
 * <ul>
 *   <li>{@code POST /internal/v1/index/batches}</li>
 *   <li>{@code POST /internal/v1/index/revoke}</li>
 * </ul>
 * 서비스 인증 header만 보내며, redirect를 거부하고, 응답의 모든 범위·카운트·불변식을 검증하며,
 * 오류에 URL·토큰·원시 응답 본문을 남기지 않는다.
 */
public class HttpBrainIndexClient implements BrainIndexClient {

    private static final String BATCHES_PATH = "/internal/v1/index/batches";
    private static final String REVOKE_PATH = "/internal/v1/index/revoke";
    /** Brain 스캔 배치 마감(120s)보다 여유 있게 커야 마감 직전 부분 완료 응답을 유실하지 않는다. */
    private static final Duration DEFAULT_BATCH_TIMEOUT = Duration.ofSeconds(180);
    private static final Set<String> VALID_BATCH_STATUSES = Set.of("SUCCEEDED", "PARTIAL", "FAILED");
    private static final Set<String> VALID_INDEX_STATUSES = Set.of(
            "INDEXING", "READY", "READY_WITH_LIMITATIONS", "FAILED");
    private static final Set<String> SAFE_REASONS = Set.of(
            "asset_revoked",
            "job_revoked",
            "stale_lease",
            "stale_attempt",
            "stale_fence",
            "fence_mismatch",
            "job_scope_mismatch",
            "url_rejected",
            "sha256_mismatch",
            "size_mismatch",
            "invalid_pdf",
            "page_count_mismatch");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final WebClient webClient;
    private final BrainServiceCredentials credentials;
    private final Duration requestTimeout;
    private final Duration batchTimeout;

    public HttpBrainIndexClient(BrainClientProperties properties, BrainServiceCredentials credentials) {
        this(properties, credentials, DEFAULT_BATCH_TIMEOUT);
    }

    public HttpBrainIndexClient(
            BrainClientProperties properties,
            BrainServiceCredentials credentials,
            Duration batchTimeout) {
        Objects.requireNonNull(properties, "properties");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.requestTimeout = properties.requestTimeout();
        this.batchTimeout = (batchTimeout != null && !batchTimeout.isZero() && !batchTimeout.isNegative())
                ? batchTimeout
                : DEFAULT_BATCH_TIMEOUT;

        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(properties.connectTimeout().toMillis()))
                .followRedirect(false);
        int maxBytes = Math.toIntExact(properties.maxResponseSize().toBytes());
        this.webClient = WebClient.builder()
                .baseUrl(properties.baseUrl().toString())
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .exchangeStrategies(ExchangeStrategies.builder()
                        .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(maxBytes))
                        .build())
                .build();
    }

    @Override
    public BrainIndexWire.BatchResponse indexBatch(BrainIndexWire.BatchRequest request) {
        return indexBatch(request, null);
    }

    @Override
    public BrainIndexWire.BatchResponse indexBatch(BrainIndexWire.BatchRequest request, Duration timeoutOverride) {
        Objects.requireNonNull(request, "request");
        boolean callerBounded = isCallerBounded(batchTimeout, timeoutOverride);
        Duration effectiveTimeout = clampTimeout(batchTimeout, timeoutOverride);
        BrainIndexWire.BatchResponse response = postJson(
                BATCHES_PATH, request, BrainIndexWire.BatchResponse.class, effectiveTimeout, callerBounded);
        validateBatchResponse(request, response);
        return response;
    }

    @Override
    public BrainIndexWire.RevokeResponse revoke(BrainIndexWire.RevokeRequest request) {
        return revoke(request, null);
    }

    @Override
    public BrainIndexWire.RevokeResponse revoke(BrainIndexWire.RevokeRequest request, Duration timeoutOverride) {
        Objects.requireNonNull(request, "request");
        boolean callerBounded = isCallerBounded(requestTimeout, timeoutOverride);
        Duration effectiveTimeout = clampTimeout(requestTimeout, timeoutOverride);
        BrainIndexWire.RevokeResponse response = postJson(
                REVOKE_PATH, request, BrainIndexWire.RevokeResponse.class, effectiveTimeout, callerBounded);
        validateRevokeResponse(request, response);
        return response;
    }

    private static boolean isCallerBounded(Duration configured, Duration override) {
        if (override == null) {
            return false;
        }
        Duration bounded = override.isNegative() || override.isZero() ? Duration.ofMillis(1) : override;
        return bounded.compareTo(configured) < 0;
    }

    private static Duration clampTimeout(Duration configured, Duration override) {
        if (override == null) {
            return configured;
        }
        Duration bounded = override.isNegative() || override.isZero() ? Duration.ofMillis(1) : override;
        return bounded.compareTo(configured) < 0 ? bounded : configured;
    }

    static void validateBatchResponse(BrainIndexWire.BatchRequest req, BrainIndexWire.BatchResponse resp) {
        if (resp == null
                || !BrainIndexWire.CONTRACT_VERSION.equals(resp.contractVersion())
                || !req.jobId().equals(resp.jobId())
                || !req.noteId().equals(resp.noteId())
                || !req.assetId().equals(resp.assetId())
                || !req.sha256().equals(resp.sha256())
                || !req.extractionVersion().equals(resp.extractionVersion())
                || resp.startPage() == null || resp.startPage() != req.startPage()
                || resp.endPage() == null || resp.endPage() != req.endPage()
                || resp.totalPages() == null || resp.totalPages() != req.totalPages()
                || resp.batchStatus() == null || !VALID_BATCH_STATUSES.contains(resp.batchStatus())
                || resp.indexStatus() == null || !VALID_INDEX_STATUSES.contains(resp.indexStatus())
                || resp.processedPages() == null || resp.processedPages() < 0
                || resp.indexedPages() == null || resp.indexedPages() < 0
                || resp.succeededPages() == null || resp.succeededPages() < 0
                || resp.limitedPages() == null || resp.limitedPages() < 0
                || resp.failedPages() == null || resp.failedPages() < 0
                || resp.vlmCalls() == null || resp.vlmCalls() < 0) {
            throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
        }
        int processed = resp.processedPages();
        int indexed = resp.indexedPages();
        int succeeded = resp.succeededPages();
        int limited = resp.limitedPages();
        int failed = resp.failedPages();
        int total = resp.totalPages();
        int batchPageCount = req.endPage() - req.startPage() + 1;

        if (processed != succeeded + limited + failed
                || indexed != succeeded + limited
                || processed > total
                || processed < batchPageCount) {
            throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
        }
        // 마지막 페이지 구간 응답은 반드시 전체 페이지가 완료된 terminal 집계여야 한다(누락 페이지 READY 승격 차단).
        if (req.endPage() == total && (processed < total || "INDEXING".equals(resp.indexStatus()))) {
            throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
        }
        boolean statusConsistent = switch (resp.indexStatus()) {
            case "INDEXING" -> processed < total;
            case "READY" -> processed == total && failed == 0 && limited == 0;
            case "READY_WITH_LIMITATIONS" -> processed == total && indexed > 0 && (failed > 0 || limited > 0);
            case "FAILED" -> processed == total && indexed == 0;
            default -> false;
        };
        if (!statusConsistent) {
            throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
        }
    }

    static void validateRevokeResponse(BrainIndexWire.RevokeRequest req, BrainIndexWire.RevokeResponse resp) {
        if (resp == null
                || !BrainIndexWire.CONTRACT_VERSION.equals(resp.contractVersion())
                || !req.noteId().equals(resp.noteId())
                || !req.assetId().equals(resp.assetId())
                || !"REVOKED".equals(resp.status())
                || resp.alreadyRevoked() == null
                || resp.purgedPages() == null
                || resp.purgedPages() < 0) {
            throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
        }
        if (req.jobId() == null) {
            // 자산 단위 revoke는 반드시 asset scope + null job_id 응답이어야 완료로 인정한다.
            if (!"asset".equals(resp.scope()) || resp.jobId() != null) {
                throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
            }
        } else {
            if (!"job".equals(resp.scope()) || !req.jobId().equals(resp.jobId())) {
                throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
            }
        }
    }

    private <T> T postJson(String path, Object payload, Class<T> responseType, Duration timeout, boolean callerBounded) {
        byte[] body;
        try {
            body = MAPPER.writeValueAsBytes(payload);
        } catch (IOException e) {
            throw BrainIndexCallException.of(BrainIndexCallException.Kind.INVALID_REQUEST);
        }
        Duration effectiveTotal = (timeout == null || timeout.isNegative() || timeout.isZero())
                ? Duration.ofMillis(1)
                : timeout;
        long deadlineNanos = System.nanoTime() + effectiveTotal.toNanos();
        BrainIndexCallException.Kind timeoutKind = callerBounded
                ? BrainIndexCallException.Kind.CALLER_BUDGET_EXCEEDED
                : BrainIndexCallException.Kind.TIMEOUT;
        try {
            return bearer()
                    .flatMap(token -> {
                        long remainingNanos = deadlineNanos - System.nanoTime();
                        if (remainingNanos <= 0L) {
                            return Mono.error(BrainIndexCallException.of(timeoutKind));
                        }
                        return webClient.post()
                                .uri(path)
                                .headers(headers -> {
                                    headers.setBearerAuth(token);
                                    headers.setAccept(List.of(MediaType.APPLICATION_JSON));
                                })
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(body)
                                .exchangeToMono(response -> parseResponse(response, responseType))
                                .timeout(Duration.ofNanos(Math.max(1_000_000L, remainingNanos)))
                                .onErrorMap(err -> mapError(err, timeoutKind));
                    })
                    .timeout(effectiveTotal)
                    .block();
        } catch (BrainIndexCallException e) {
            throw e;
        } catch (RuntimeException e) {
            Throwable mapped = mapError(e, timeoutKind);
            if (mapped instanceof BrainIndexCallException bce) {
                throw bce;
            }
            throw BrainIndexCallException.of(BrainIndexCallException.Kind.TRANSPORT_LOST);
        }
    }

    private Mono<String> bearer() {
        return Mono.fromCallable(credentials::bearerToken)
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(requestTimeout)
                .onErrorMap(error -> BrainIndexCallException.of(BrainIndexCallException.Kind.CREDENTIALS_UNAVAILABLE));
    }

    private static <T> Mono<T> parseResponse(ClientResponse response, Class<T> type) {
        int status = response.statusCode().value();
        if (status != 200) {
            return response.bodyToMono(String.class)
                    .map(body -> classifyError(status, safeTree(body)))
                    .onErrorResume(err -> Mono.just(classifyError(status, null)))
                    .defaultIfEmpty(classifyError(status, null))
                    .flatMap(Mono::error);
        }
        return response.bodyToMono(byte[].class)
                .switchIfEmpty(Mono.error(() -> BrainIndexCallException.of(
                        BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null)))
                .map(bytes -> {
                    try {
                        return MAPPER.readValue(bytes, type);
                    } catch (IOException e) {
                        throw BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE, 200, null);
                    }
                });
    }

    static BrainIndexCallException classifyError(int status, JsonNode body) {
        String error = text(body, "error");
        String rawReason = text(body, "reason");
        String safeReason = rawReason != null && SAFE_REASONS.contains(rawReason) ? rawReason : null;
        return switch (status) {
            case 400 -> BrainIndexCallException.of(BrainIndexCallException.Kind.INVALID_REQUEST, status, safeReason);
            case 401, 403 -> BrainIndexCallException.of(BrainIndexCallException.Kind.AUTH_REJECTED, status, null);
            case 409 -> {
                if ("revoked".equals(error)) {
                    yield BrainIndexCallException.of(BrainIndexCallException.Kind.REVOKED, status, safeReason);
                }
                if ("stale_lease".equals(error)
                        || "stale_attempt".equals(error)
                        || "stale_fence".equals(error)
                        || "fence_mismatch".equals(error)
                        || "stale_lease".equals(rawReason)
                        || "stale_attempt".equals(rawReason)
                        || "stale_fence".equals(rawReason)
                        || "fence_mismatch".equals(rawReason)) {
                    yield BrainIndexCallException.of(BrainIndexCallException.Kind.STALE_LEASE, status, safeReason);
                }
                yield BrainIndexCallException.of(BrainIndexCallException.Kind.JOB_SCOPE_MISMATCH, status, safeReason);
            }
            case 413 -> BrainIndexCallException.of(BrainIndexCallException.Kind.REQUEST_TOO_LARGE, status, null);
            case 422 -> BrainIndexCallException.of(BrainIndexCallException.Kind.ASSET_READ_REJECTED, status, safeReason);
            case 429, 503 -> BrainIndexCallException.of(BrainIndexCallException.Kind.UNAVAILABLE, status, null);
            case 502 -> BrainIndexCallException.of(BrainIndexCallException.Kind.ASSET_READ_FAILED, status, null);
            default -> BrainIndexCallException.of(
                    status >= 500
                            ? BrainIndexCallException.Kind.UNAVAILABLE
                            : BrainIndexCallException.Kind.UNEXPECTED_STATUS,
                    status,
                    null);
        };
    }

    private Throwable mapError(Throwable error, BrainIndexCallException.Kind timeoutKind) {
        if (error instanceof BrainIndexCallException) {
            return error;
        }
        if (error instanceof TimeoutException || error.getCause() instanceof TimeoutException) {
            return BrainIndexCallException.of(timeoutKind);
        }
        if (error instanceof DataBufferLimitException || error.getCause() instanceof DataBufferLimitException) {
            return BrainIndexCallException.of(BrainIndexCallException.Kind.MALFORMED_RESPONSE);
        }
        if (error instanceof WebClientRequestException
                || error instanceof PrematureCloseException
                || error instanceof IOException
                || error instanceof WebClientResponseException
                || error.getCause() instanceof PrematureCloseException
                || error.getCause() instanceof IOException) {
            return BrainIndexCallException.of(BrainIndexCallException.Kind.TRANSPORT_LOST);
        }
        return BrainIndexCallException.of(BrainIndexCallException.Kind.TRANSPORT_LOST);
    }

    private static JsonNode safeTree(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            return null;
        }
    }

    private static String text(JsonNode body, String field) {
        JsonNode node = body == null ? null : body.get(field);
        return node != null && node.isTextual() ? node.textValue() : null;
    }
}
