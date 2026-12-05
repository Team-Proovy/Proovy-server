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
                BrainIndexWire.CONTRACT_VERSION, "job-1", "10", "20",
                BrainIndexWire.ASSET_KIND_NOTE_ASSET, BrainIndexWire.MIME_PDF,
                "a".repeat(64), 1024L, 40, 1, 20, "pdf-index-v1", secretSignedUrl);

        assertThat(req.toString()).doesNotContain("supersecret").contains("<redacted>");

        BrainIndexWire.BatchResponse batchResp = client.indexBatch(req);
        assertThat(batchAuth.get()).isEqualTo("Bearer test-shared-token");
        assertThat(batchBody.get()).contains("\"contract_version\":\"internal-index-v1\"");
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
                BrainIndexWire.CONTRACT_VERSION, "job-1", "10", "20",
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
    }

    private static HttpBrainIndexClient newClient(int port) {
        BrainClientProperties props = new BrainClientProperties(
                URI.create("http://127.0.0.1:" + port),
                new BrainClientProperties.Auth(BrainClientProperties.AuthMode.SHARED_TOKEN, null, "test-shared-token"),
                Duration.ofSeconds(2),
                Duration.ofSeconds(5),
                Duration.ofSeconds(15),
                Duration.ofSeconds(30),
                DataSize.ofMegabytes(2));
        return new HttpBrainIndexClient(props, new SharedTokenCredentials("test-shared-token"), Duration.ofSeconds(5));
    }
}
