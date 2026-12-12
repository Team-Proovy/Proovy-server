package com.proovy.global.infra.brain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

class HttpBrainIndexClientTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void indexBatchAndRevokeMatchInternalIndexV1WireAndRedactReadUrl() throws IOException {
        AtomicReference<String> batchAuth = new AtomicReference<>();
        AtomicReference<String> batchBody = new AtomicReference<>();
        AtomicReference<String> revokeBody = new AtomicReference<>();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/index/batches", exchange -> {
            batchAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            batchBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = """
                    {
                      "contract_version": "internal-index-v1",
                      "job_id": "job-1",
                      "note_id": "10",
                      "asset_id": "20",
                      "sha256": "%s",
                      "extraction_version": "pdf-index-v1",
                      "start_page": 1,
                      "end_page": 20,
                      "total_pages": 40,
                      "batch_status": "SUCCEEDED",
                      "index_status": "INDEXING",
                      "processed_pages": 20,
                      "indexed_pages": 20,
                      "succeeded_pages": 20,
                      "limited_pages": 0,
                      "failed_pages": 0,
                      "vlm_calls": 0,
                      "pages": [
                        {
                          "page_number": 1,
                          "status": "SUCCEEDED",
                          "extraction_method": "text_layer",
                          "page_role": "problem",
                          "is_answer_key": false,
                          "is_solution": false,
                          "unit_title": "1단원",
                          "problem_numbers": [1, 2],
                          "failure_code": null
                        }
                      ]
                    }
                    """.formatted("a".repeat(64)).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/internal/v1/index/revoke", exchange -> {
            revokeBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = """
                    {
                      "contract_version": "internal-index-v1",
                      "note_id": "10",
                      "asset_id": "20",
                      "job_id": null,
                      "scope": "asset",
                      "status": "REVOKED",
                      "already_revoked": false,
                      "purged_pages": 20
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();

        HttpBrainIndexClient client = newClient(server.getAddress().getPort());
        String secretSignedUrl = "https://storage.googleapis.com/bucket/a.pdf?X-Goog-Signature=supersecret";
        BrainIndexWire.BatchRequest req = new BrainIndexWire.BatchRequest(
                BrainIndexWire.CONTRACT_VERSION, "job-1", 1, "fence-secret-1", "10", "20",
                BrainIndexWire.ASSET_KIND_NOTE_ASSET, BrainIndexWire.MIME_PDF,
                "a".repeat(64), 1024L, 40, 1, 20, "pdf-index-v1", secretSignedUrl);

        assertThat(req.toString())
                .doesNotContain("supersecret")
                .doesNotContain("fence-secret-1")
                .contains("<redacted>");

        BrainIndexWire.BatchResponse batchResp = client.indexBatch(req);
        assertThat(batchAuth.get()).isEqualTo("Bearer test-shared-token");
        assertThat(batchBody.get()).contains("\"contract_version\":\"internal-index-v1\"");
        assertThat(batchBody.get()).contains("\"attempt\":1");
        assertThat(batchBody.get()).contains("\"fence_token\":\"fence-secret-1\"");
        assertThat(batchBody.get()).contains("\"asset_kind\":\"note_asset\"");
        assertThat(batchResp.indexStatus()).isEqualTo("INDEXING");
        assertThat(batchResp.indexedPages()).isEqualTo(20);
        assertThat(batchResp.pages()).hasSize(1);

        BrainIndexWire.RevokeResponse revokeResp = client.revoke(new BrainIndexWire.RevokeRequest(
                BrainIndexWire.CONTRACT_VERSION, "10", "20", null, "asset_deleted"));
        assertThat(revokeBody.get()).contains("\"reason\":\"asset_deleted\"");
        assertThat(revokeResp.status()).isEqualTo("REVOKED");
        assertThat(revokeResp.purgedPages()).isEqualTo(20);
    }

    @Test
    void classifiesRevokedAndRetryableErrorsWithoutLeakingReadUrl() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/index/batches", exchange -> {
            byte[] resp = "{\"error\":\"revoked\",\"reason\":\"asset_revoked\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(409, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();

        HttpBrainIndexClient client = newClient(server.getAddress().getPort());
        String secretSignedUrl = "https://storage.googleapis.com/bucket/a.pdf?X-Goog-Signature=topsecret";
        BrainIndexWire.BatchRequest req = new BrainIndexWire.BatchRequest(
                BrainIndexWire.CONTRACT_VERSION, "job-1", 1, "fence-1", "10", "20",
                BrainIndexWire.ASSET_KIND_NOTE_ASSET, BrainIndexWire.MIME_PDF,
                "a".repeat(64), 1024L, 40, 1, 20, "pdf-index-v1", secretSignedUrl);

        assertThatThrownBy(() -> client.indexBatch(req))
                .isInstanceOf(BrainIndexCallException.class)
                .satisfies(err -> {
                    BrainIndexCallException bce = (BrainIndexCallException) err;
                    assertThat(bce.kind()).isEqualTo(BrainIndexCallException.Kind.REVOKED);
                    assertThat(bce.reason()).isEqualTo("asset_revoked");
                    assertThat(bce.isRetryable()).isFalse();
                    assertThat(bce.getMessage()).doesNotContain("topsecret");
                });

        // 422 url_rejected is retryable (fresh signed URL), whereas sha256_mismatch is non-retryable.
        assertThat(BrainIndexCallException.of(BrainIndexCallException.Kind.ASSET_READ_REJECTED, 422, "url_rejected")
                .isRetryable()).isTrue();
        assertThat(BrainIndexCallException.of(BrainIndexCallException.Kind.ASSET_READ_REJECTED, 422, "sha256_mismatch")
                .isRetryable()).isFalse();
        assertThat(BrainIndexCallException.of(BrainIndexCallException.Kind.ASSET_READ_FAILED, 502, null)
                .isRetryable()).isTrue();
        assertThat(BrainIndexCallException.of(BrainIndexCallException.Kind.UNAVAILABLE, 503, null)
                .isRetryable()).isTrue();

        // 409 stale_lease / stale_attempt / fence_mismatch -> STALE_LEASE (non-retryable, fenced-out)
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(HttpBrainIndexClient.classifyError(409, mapper.readTree("{\"error\":\"conflict\",\"reason\":\"stale_attempt\"}")).kind())
                .isEqualTo(BrainIndexCallException.Kind.STALE_LEASE);
        assertThat(HttpBrainIndexClient.classifyError(409, mapper.readTree("{\"error\":\"conflict\",\"reason\":\"fence_mismatch\"}")).kind())
                .isEqualTo(BrainIndexCallException.Kind.STALE_LEASE);

        // 504 batch_deadline_exceeded -> UNAVAILABLE (retryable with cursor retained)
        BrainIndexCallException deadline504 = HttpBrainIndexClient.classifyError(
                504, mapper.readTree("{\"error\":\"batch_deadline_exceeded\"}"));
        assertThat(deadline504.kind()).isEqualTo(BrainIndexCallException.Kind.UNAVAILABLE);
        assertThat(deadline504.httpStatus()).isEqualTo(504);
        assertThat(deadline504.isRetryable()).isTrue();
    }

    @Test
    void rejectsMalformedBatchAndMismatchedScopeRevokeAcks() throws IOException {
        String sha = "a".repeat(64);
        BrainIndexWire.BatchRequest req = new BrainIndexWire.BatchRequest(
                BrainIndexWire.CONTRACT_VERSION, "job-1", 1, "fence-1", "10", "20",
                BrainIndexWire.ASSET_KIND_NOTE_ASSET, BrainIndexWire.MIME_PDF,
                sha, 1024L, 40, 1, 20, "pdf-index-v1", "https://storage.googleapis.com/b/o?sig=1");

        // Mismatched page range
        BrainIndexWire.BatchResponse badRange = new BrainIndexWire.BatchResponse(
                BrainIndexWire.CONTRACT_VERSION, "job-1", "10", "20", sha, "pdf-index-v1",
                1, 10, 40, "SUCCEEDED", "INDEXING", 10, 10, 10, 0, 0, 0, java.util.List.of());
        assertThatThrownBy(() -> HttpBrainIndexClient.validateBatchResponse(req, badRange))
                .isInstanceOf(BrainIndexCallException.class)
                .extracting(e -> ((BrainIndexCallException) e).kind())
                .isEqualTo(BrainIndexCallException.Kind.MALFORMED_RESPONSE);

        // Missing count (null) instead of defaulting to 0
        BrainIndexWire.BatchResponse missingCount = new BrainIndexWire.BatchResponse(
                BrainIndexWire.CONTRACT_VERSION, "job-1", "10", "20", sha, "pdf-index-v1",
                1, 20, 40, "SUCCEEDED", "INDEXING", null, 20, 20, 0, 0, 0, java.util.List.of());
        assertThatThrownBy(() -> HttpBrainIndexClient.validateBatchResponse(req, missingCount))
                .isInstanceOf(BrainIndexCallException.class);

        // Inconsistent READY status when processed < total
        BrainIndexWire.BatchResponse prematureReady = new BrainIndexWire.BatchResponse(
                BrainIndexWire.CONTRACT_VERSION, "job-1", "10", "20", sha, "pdf-index-v1",
                1, 20, 40, "SUCCEEDED", "READY", 20, 20, 20, 0, 0, 0, java.util.List.of());
        assertThatThrownBy(() -> HttpBrainIndexClient.validateBatchResponse(req, prematureReady))
                .isInstanceOf(BrainIndexCallException.class);

        // Incomplete final-range ack (pages 21..25 of 25 returning INDEXING with only 5 processed pages)
        BrainIndexWire.BatchRequest finalRangeReq = new BrainIndexWire.BatchRequest(
                BrainIndexWire.CONTRACT_VERSION, "job-1", 1, "fence-1", "10", "20",
                BrainIndexWire.ASSET_KIND_NOTE_ASSET, BrainIndexWire.MIME_PDF,
                sha, 1024L, 25, 21, 25, "pdf-index-v1", "https://storage.googleapis.com/b/o?sig=1");
        BrainIndexWire.BatchResponse incompleteFinalAck = new BrainIndexWire.BatchResponse(
                BrainIndexWire.CONTRACT_VERSION, "job-1", "10", "20", sha, "pdf-index-v1",
                21, 25, 25, "SUCCEEDED", "INDEXING", 5, 5, 5, 0, 0, 0, java.util.List.of());
        assertThatThrownBy(() -> HttpBrainIndexClient.validateBatchResponse(finalRangeReq, incompleteFinalAck))
                .isInstanceOf(BrainIndexCallException.class)
                .extracting(e -> ((BrainIndexCallException) e).kind())
                .isEqualTo(BrainIndexCallException.Kind.MALFORMED_RESPONSE);

        // Job-scoped revoke ack must NOT complete an asset-wide revoke request
        BrainIndexWire.RevokeRequest assetWideReq = new BrainIndexWire.RevokeRequest(
                BrainIndexWire.CONTRACT_VERSION, "10", "20", null, "asset_deleted");
        BrainIndexWire.RevokeResponse jobScopedAck = new BrainIndexWire.RevokeResponse(
                BrainIndexWire.CONTRACT_VERSION, "10", "20", "job-1", "job", "REVOKED", false, 5);
        assertThatThrownBy(() -> HttpBrainIndexClient.validateRevokeResponse(assetWideReq, jobScopedAck))
                .isInstanceOf(BrainIndexCallException.class)
                .extracting(e -> ((BrainIndexCallException) e).kind())
                .isEqualTo(BrainIndexCallException.Kind.MALFORMED_RESPONSE);
    }

    @Test
    void indexBatchAndRevokeClampHttpTimeoutToShorterCallerBudget() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/index/batches", exchange -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/internal/v1/index/revoke", exchange -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        HttpBrainIndexClient client = newClient(server.getAddress().getPort());
        BrainIndexWire.BatchRequest batchReq = new BrainIndexWire.BatchRequest(
                BrainIndexWire.CONTRACT_VERSION, "job-timeout", 1, "fence-1", "10", "20",
                BrainIndexWire.ASSET_KIND_NOTE_ASSET, BrainIndexWire.MIME_PDF,
                "a".repeat(64), 1024L, 5, 1, 5, "pdf-index-v1", "https://storage.example/signed");
        BrainIndexWire.RevokeRequest revokeReq = new BrainIndexWire.RevokeRequest(
                BrainIndexWire.CONTRACT_VERSION, "10", "20", null, "asset_deleted");

        assertThatThrownBy(() -> client.indexBatch(batchReq, Duration.ofMillis(120)))
                .isInstanceOf(BrainIndexCallException.class)
                .extracting(e -> ((BrainIndexCallException) e).kind())
                .isEqualTo(BrainIndexCallException.Kind.CALLER_BUDGET_EXCEEDED);

        assertThatThrownBy(() -> client.revoke(revokeReq, Duration.ofMillis(120)))
                .isInstanceOf(BrainIndexCallException.class)
                .extracting(e -> ((BrainIndexCallException) e).kind())
                .isEqualTo(BrainIndexCallException.Kind.CALLER_BUDGET_EXCEEDED);
    }

    @Test
    void configuredRequestTimeoutShorterThanCallerBudgetProducesRemoteTimeout() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/index/revoke", exchange -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        BrainClientProperties shortRequestProps = new BrainClientProperties(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                new BrainClientProperties.Auth(BrainClientProperties.AuthMode.SHARED_TOKEN, null, "test-shared-token"),
                Duration.ofSeconds(2),
                Duration.ofMillis(150),
                Duration.ofSeconds(15),
                Duration.ofSeconds(15),
                Duration.ofSeconds(15),
                Duration.ofSeconds(30),
                DataSize.ofMegabytes(2));
        HttpBrainIndexClient client = new HttpBrainIndexClient(
                shortRequestProps, new SharedTokenCredentials("test-shared-token"), Duration.ofSeconds(5));
        BrainIndexWire.RevokeRequest revokeReq = new BrainIndexWire.RevokeRequest(
                BrainIndexWire.CONTRACT_VERSION, "10", "20", null, "asset_deleted");

        // Configured requestTimeout (150ms) is shorter than caller stage budget (2000ms) -> real remote TIMEOUT.
        assertThatThrownBy(() -> client.revoke(revokeReq, Duration.ofSeconds(2)))
                .isInstanceOf(BrainIndexCallException.class)
                .extracting(e -> ((BrainIndexCallException) e).kind())
                .isEqualTo(BrainIndexCallException.Kind.TIMEOUT);
    }

    @Test
    void slowBearerTokenAcquisitionSharesSingleDeadlineWithHttpCall() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/index/batches", exchange -> {
            try {
                Thread.sleep(350);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/internal/v1/index/revoke", exchange -> {
            try {
                Thread.sleep(350);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        BrainClientProperties props = new BrainClientProperties(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                new BrainClientProperties.Auth(BrainClientProperties.AuthMode.SHARED_TOKEN, null, "test-shared-token"),
                Duration.ofSeconds(2),
                Duration.ofSeconds(25),
                Duration.ofSeconds(15),
                Duration.ofSeconds(15),
                Duration.ofSeconds(15),
                Duration.ofSeconds(30),
                DataSize.ofMegabytes(2));

        // 1. Slow token acquisition (600ms) must be cut off by caller's 150ms budget, not 25s requestTimeout.
        BrainServiceCredentials slowCreds = () -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            return "late-token";
        };
        HttpBrainIndexClient slowAuthClient = new HttpBrainIndexClient(props, slowCreds, Duration.ofSeconds(30));
        BrainIndexWire.BatchRequest batchReq = new BrainIndexWire.BatchRequest(
                BrainIndexWire.CONTRACT_VERSION, "job-slow-auth", 1, "fence-1", "10", "20",
                BrainIndexWire.ASSET_KIND_NOTE_ASSET, BrainIndexWire.MIME_PDF,
                "a".repeat(64), 1024L, 5, 1, 5, "pdf-index-v1", "https://storage.example/signed");
        BrainIndexWire.RevokeRequest revokeReq = new BrainIndexWire.RevokeRequest(
                BrainIndexWire.CONTRACT_VERSION, "10", "20", null, "asset_deleted");

        long t0 = System.nanoTime();
        assertThatThrownBy(() -> slowAuthClient.indexBatch(batchReq, Duration.ofMillis(150)))
                .isInstanceOf(BrainIndexCallException.class)
                .extracting(e -> ((BrainIndexCallException) e).kind())
                .isEqualTo(BrainIndexCallException.Kind.CALLER_BUDGET_EXCEEDED);
        long elapsedAuthBatchMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertThat(elapsedAuthBatchMs).isLessThan(550L);

        long t1 = System.nanoTime();
        assertThatThrownBy(() -> slowAuthClient.revoke(revokeReq, Duration.ofMillis(150)))
                .isInstanceOf(BrainIndexCallException.class)
                .extracting(e -> ((BrainIndexCallException) e).kind())
                .isEqualTo(BrainIndexCallException.Kind.CALLER_BUDGET_EXCEEDED);
        long elapsedAuthRevokeMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);
        assertThat(elapsedAuthRevokeMs).isLessThan(550L);

        // 2. Partial auth delay (120ms) + slow HTTP (350ms) must share one 220ms total deadline.
        BrainServiceCredentials partialCreds = () -> {
            try {
                Thread.sleep(120);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            return "test-shared-token";
        };
        HttpBrainIndexClient sharedBudgetClient = new HttpBrainIndexClient(props, partialCreds, Duration.ofSeconds(30));
        long t2 = System.nanoTime();
        assertThatThrownBy(() -> sharedBudgetClient.indexBatch(batchReq, Duration.ofMillis(220)))
                .isInstanceOf(BrainIndexCallException.class)
                .extracting(e -> ((BrainIndexCallException) e).kind())
                .isEqualTo(BrainIndexCallException.Kind.CALLER_BUDGET_EXCEEDED);
        long elapsedCombinedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2);
        assertThat(elapsedCombinedMs).isLessThan(450L);
    }

    private static HttpBrainIndexClient newClient(int port) {
        BrainClientProperties props = new BrainClientProperties(
                URI.create("http://127.0.0.1:" + port),
                new BrainClientProperties.Auth(BrainClientProperties.AuthMode.SHARED_TOKEN, null, "test-shared-token"),
                Duration.ofSeconds(2),
                Duration.ofSeconds(5),
                Duration.ofSeconds(15),
                Duration.ofSeconds(15),
                Duration.ofSeconds(15),
                Duration.ofSeconds(30),
                DataSize.ofMegabytes(2));
        return new HttpBrainIndexClient(props, new SharedTokenCredentials("test-shared-token"), Duration.ofSeconds(5));
    }
}
