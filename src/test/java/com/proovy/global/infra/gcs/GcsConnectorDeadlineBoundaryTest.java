package com.proovy.global.infra.gcs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.cloud.storage.Storage;
import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.repository.AssetThumbnailJobRepository;
import com.proovy.domain.asset.service.StorageCleanupOutboxService;
import com.proovy.domain.note.repository.NoteRepository;
import com.proovy.global.config.GcsConfig;
import com.proovy.global.config.GcsProperties;
import com.proovy.global.config.GcsProperties.LocalEmulator;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import com.proovy.global.response.ErrorCode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationContext;

/**
 * 실제 {@link GcsConfig#gcsStorage(GcsProperties)} + {@link GcsServiceImpl} +
 * {@link DeadlineAwareHttpTransport} + 로컬 HTTP 서버 경계에서
 * 메타데이터 조회·트릭클 스트림 읽기·업로드·목록·삭제·재시도 루프가 Job의 남은 wall-clock deadline에
 * 실제 구속되는지와, 썸네일 업로드 타임아웃/취소 시 per-attempt outbox 안전망이 보존되는지를 검증한다.
 */
class GcsConnectorDeadlineBoundaryTest {

    private static final String BUCKET = "proovy-deadline-test";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void realGcsConnectorEnforcesRemainingWallClockDeadlineAcrossMetaStreamUploadListRetryAndDelete() throws Exception {
        DelayingGcsHttpServer server = new DelayingGcsHttpServer(BUCKET);
        try {
            GcsServiceImpl gcs = createRealGcsService(server.baseUrl());
            String key = "users/1/notes/10/confirmed/uuid-dead_doc.pdf";
            server.objects.put(key, "sample-content".repeat(200).getBytes(StandardCharsets.UTF_8));

            // 1) 메타데이터 GET이 2,000ms 지연될 때 150ms 예산으로 즉시 중단
            server.metaDelayMs = 2_000L;
            long t1 = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(150L)) {
                assertThatThrownBy(() -> gcs.readFileBytesBounded(key, 1024 * 1024, ErrorCode.ASSET4002))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.COMMON500);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1)).isLessThan(1_200L);
            server.metaDelayMs = 0L;

            // 2) 메타데이터는 즉시 응답하지만 다운로드 본문이 30ms마다 소량씩 trickle 전송(총 2,400ms)할 때
            //    150ms 예산으로 스트림 중간에 즉시 중단
            server.streamTrickleChunks = 80;
            server.streamTrickleChunkDelayMs = 30L;
            long t2 = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(150L)) {
                assertThatThrownBy(() -> gcs.readFileBytesBounded(key, 1024 * 1024, ErrorCode.ASSET4002))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.COMMON500);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2)).isLessThan(1_200L);
            server.streamTrickleChunks = 0;

            // 3) 업로드가 2,000ms 지연될 때 150ms 예산으로 즉시 중단
            server.uploadDelayMs = 2_000L;
            long t3 = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(150L)) {
                assertThatThrownBy(() -> gcs.uploadFile(
                        "users/1/notes/10/thumbnails/uuid-slow-up_t2_thumb.jpg",
                        new ByteArrayInputStream(new byte[] {1, 2, 3, 4}),
                        4L,
                        "image/jpeg"))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.COMMON500);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t3)).isLessThan(1_200L);
            server.uploadDelayMs = 0L;

            // 4) listObjectsPage가 2,000ms 지연될 때 150ms 예산으로 즉시 중단
            server.listDelayMs = 2_000L;
            long t4 = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(150L)) {
                assertThatThrownBy(() -> gcs.listObjectsPage("users/", null, 200))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.COMMON500);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t4)).isLessThan(1_200L);
            server.listDelayMs = 0L;

            // 5) listObjectsPage가 503을 반복 반환할 때도 SDK 재시도가 150ms 예산을 초과하지 않음
            server.listReturn503 = true;
            server.listDelayMs = 60L;
            server.listCalls.set(0);
            long t5 = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(150L)) {
                assertThatThrownBy(() -> gcs.listObjectsPage("users/", "tok-keep", 200))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.COMMON500);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t5)).isLessThan(1_200L);
            assertThat(server.listCalls.get()).isLessThanOrEqualTo(2);
            server.listReturn503 = false;
            server.listDelayMs = 0L;

            // 6) generationMatch 삭제가 2,000ms 지연될 때 150ms 예산으로 즉시 중단
            server.deleteDelayMs = 2_000L;
            long t6 = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(150L)) {
                assertThatThrownBy(() -> gcs.deleteFile(key, 42L))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.COMMON500);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t6)).isLessThan(1_200L);
        } finally {
            server.close();
        }
    }

    @Test
    void thumbnailPipelineEnforcesRealGcsUploadDeadlineWithPerAttemptOutboxAndSkipsUploadIfExpiredBeforeWrite()
            throws Exception {
        DelayingGcsHttpServer server = new DelayingGcsHttpServer(BUCKET);
        try {
            GcsServiceImpl realGcs = createRealGcsService(server.baseUrl());
            byte[] pngBytes = createTinyPng();
            String confirmedKey = "users/1/notes/10/confirmed/uuid-adapter-thumb_img.png";
            server.objects.put(confirmedKey, pngBytes);

            Asset asset = Asset.builder()
                    .userId(1L)
                    .noteId(10L)
                    .fileName("img.png")
                    .fileSize((long) pngBytes.length)
                    .mimeType("image/png")
                    .objectKey(confirmedKey)
                    .source(Asset.AssetSource.upload)
                    .status(AssetStatus.ACTIVE)
                    .build();
            org.springframework.test.util.ReflectionTestUtils.setField(asset, "id", 77L);

            // Case A: 실제 GCS 업로드가 2,000ms 지연될 때 250ms 남은 예산으로 중단되고
            //         per-attempt 안전망 outbox 즉시 수거가 등록되며 최종 링크는 호출되지 않는다
            AssetRepository assetRepoA = mock(AssetRepository.class);
            NoteRepository noteRepoA = mock(NoteRepository.class);
            StorageCleanupOutboxService outboxA = mock(StorageCleanupOutboxService.class);
            AssetThumbnailJobRepository jobRepoA = mock(AssetThumbnailJobRepository.class);
            ApplicationContext ctxA = mock(ApplicationContext.class);

            when(assetRepoA.findById(77L)).thenReturn(Optional.of(asset));
            when(assetRepoA.existsByIdAndStatusAndPendingThumbnailObjectKey(eq(77L), eq(AssetStatus.ACTIVE), anyString()))
                    .thenReturn(true);
            when(outboxA.enqueueInCurrentTx(anyString(), any(), any(LocalDateTime.class)))
                    .thenReturn(101L, 102L);
            when(outboxA.isNeverClaimed(anyLong())).thenReturn(true);
            when(jobRepoA.findByIdForUpdate(55L)).thenReturn(Optional.of(claimedJobEntity(55L, 77L, "tok-a", 1)));
            when(jobRepoA.existsActiveClaim(eq(55L), eq("tok-a"), eq(1), any(LocalDateTime.class))).thenReturn(true);

            ThumbnailService serviceA = new ThumbnailService(realGcs, assetRepoA, noteRepoA, outboxA, jobRepoA, ctxA);
            when(ctxA.getBean(ThumbnailService.class)).thenReturn(serviceA);

            server.uploadDelayMs = 2_000L;
            server.uploadCalls.set(0);
            long deadlineA = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250L);
            long startA = System.nanoTime();
            serviceA.executeClaimedThumbnailJob(
                    new ThumbnailService.ClaimedThumbnailJob(55L, 77L, "tok-a", 1, 1),
                    deadlineA,
                    System::nanoTime);
            long elapsedA = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startA);

            assertThat(elapsedA).isLessThan(1_500L);
            assertThat(server.uploadCalls.get()).isGreaterThanOrEqualTo(1);
            ArgumentCaptor<String> cleanupKeyCaptor = ArgumentCaptor.forClass(String.class);
            verify(outboxA).enqueueRequiresNew(cleanupKeyCaptor.capture(), eq(null), any(LocalDateTime.class));
            assertThat(cleanupKeyCaptor.getValue()).endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX);
            verify(jobRepoA).recordFailureIfOwned(
                    eq(55L), eq("tok-a"), eq(1), eq(false), anyString(), any(LocalDateTime.class), any(LocalDateTime.class));
            assertThat(asset.getThumbnailObjectKey()).isNull();

            // Case B: intent/pre-write 검사 도중 deadline이 만료되면 외부 업로드를 아예 시작하지 않는다 (HTTP upload 0회)
            server.uploadDelayMs = 0L;
            server.uploadCalls.set(0);
            AtomicLong fakeClock = new AtomicLong(1_000_000L);
            long deadlineB = fakeClock.get() + TimeUnit.MILLISECONDS.toNanos(500L);

            AssetRepository assetRepoB = mock(AssetRepository.class);
            NoteRepository noteRepoB = mock(NoteRepository.class);
            StorageCleanupOutboxService outboxB = mock(StorageCleanupOutboxService.class);
            AssetThumbnailJobRepository jobRepoB = mock(AssetThumbnailJobRepository.class);
            ApplicationContext ctxB = mock(ApplicationContext.class);

            when(assetRepoB.findById(77L)).thenReturn(Optional.of(asset));
            when(outboxB.enqueueInCurrentTx(anyString(), any(), any(LocalDateTime.class)))
                    .thenAnswer(inv -> {
                        // intent 기록 도중 deadline을 넘기도록 시계를 전진
                        fakeClock.addAndGet(TimeUnit.MILLISECONDS.toNanos(600L));
                        return 201L;
                    });
            when(outboxB.isNeverClaimed(anyLong())).thenReturn(true);
            when(jobRepoB.findByIdForUpdate(56L)).thenReturn(Optional.of(claimedJobEntity(56L, 77L, "tok-b", 1)));
            when(jobRepoB.existsActiveClaim(eq(56L), eq("tok-b"), eq(1), any(LocalDateTime.class))).thenReturn(true);

            ThumbnailService serviceB = new ThumbnailService(realGcs, assetRepoB, noteRepoB, outboxB, jobRepoB, ctxB);
            when(ctxB.getBean(ThumbnailService.class)).thenReturn(serviceB);

            serviceB.executeClaimedThumbnailJob(
                    new ThumbnailService.ClaimedThumbnailJob(56L, 77L, "tok-b", 1, 1),
                    deadlineB,
                    fakeClock::get);

            assertThat(server.uploadCalls.get()).isZero();
            verify(jobRepoB).recordFailureIfOwned(
                    eq(56L), eq("tok-b"), eq(1), eq(false), anyString(), any(LocalDateTime.class), any(LocalDateTime.class));

            // Case C: pre-write 검사(isAsyncThumbnailAttemptStillValid) 도중 deadline이 만료되어도
            //         외부 업로드를 시작하지 않는다 (HTTP upload 0회)
            server.uploadCalls.set(0);
            AtomicLong fakeClockC = new AtomicLong(1_000_000L);
            long deadlineC = fakeClockC.get() + TimeUnit.MILLISECONDS.toNanos(500L);

            AssetRepository assetRepoC = mock(AssetRepository.class);
            NoteRepository noteRepoC = mock(NoteRepository.class);
            StorageCleanupOutboxService outboxC = mock(StorageCleanupOutboxService.class);
            AssetThumbnailJobRepository jobRepoC = mock(AssetThumbnailJobRepository.class);
            ApplicationContext ctxC = mock(ApplicationContext.class);

            when(assetRepoC.findById(77L)).thenReturn(Optional.of(asset));
            when(assetRepoC.existsByIdAndStatusAndPendingThumbnailObjectKey(eq(77L), eq(AssetStatus.ACTIVE), anyString()))
                    .thenReturn(true);
            when(outboxC.enqueueInCurrentTx(anyString(), any(), any(LocalDateTime.class)))
                    .thenReturn(301L, 302L);
            when(outboxC.isNeverClaimed(anyLong())).thenAnswer(inv -> {
                fakeClockC.addAndGet(TimeUnit.MILLISECONDS.toNanos(600L));
                return true;
            });
            when(jobRepoC.findByIdForUpdate(57L)).thenReturn(Optional.of(claimedJobEntity(57L, 77L, "tok-c", 1)));
            when(jobRepoC.existsActiveClaim(eq(57L), eq("tok-c"), eq(1), any(LocalDateTime.class))).thenReturn(true);

            ThumbnailService serviceC = new ThumbnailService(realGcs, assetRepoC, noteRepoC, outboxC, jobRepoC, ctxC);
            when(ctxC.getBean(ThumbnailService.class)).thenReturn(serviceC);

            serviceC.executeClaimedThumbnailJob(
                    new ThumbnailService.ClaimedThumbnailJob(57L, 77L, "tok-c", 1, 1),
                    deadlineC,
                    fakeClockC::get);

            assertThat(server.uploadCalls.get()).isZero();
            verify(jobRepoC).recordFailureIfOwned(
                    eq(57L), eq("tok-c"), eq(1), eq(false), anyString(), any(LocalDateTime.class), any(LocalDateTime.class));
        } finally {
            server.close();
        }
    }

    private static com.proovy.domain.asset.entity.AssetThumbnailJob claimedJobEntity(
            Long id, Long assetId, String token, int generation) {
        com.proovy.domain.asset.entity.AssetThumbnailJob job =
                com.proovy.domain.asset.entity.AssetThumbnailJob.builder()
                        .assetId(assetId)
                        .status(com.proovy.domain.asset.entity.AssetThumbnailJob.Status.RUNNING)
                        .generation(generation)
                        .attempts(1)
                        .maxAttempts(5)
                        .nextAttemptAt(LocalDateTime.now().minusSeconds(5))
                        .build();
        org.springframework.test.util.ReflectionTestUtils.setField(job, "id", id);
        org.springframework.test.util.ReflectionTestUtils.setField(job, "claimToken", token);
        org.springframework.test.util.ReflectionTestUtils.setField(job, "claimedUntil", LocalDateTime.now().plusMinutes(3));
        return job;
    }

    private static GcsServiceImpl createRealGcsService(String baseUrl) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(kp.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        GcsConfig config = new GcsConfig();
        GcsProperties props = new GcsProperties(
                "local-project",
                BUCKET,
                baseUrl,
                15,
                new LocalEmulator(true, "https://storage.proovy.local", null, pem, "local-signer@proovy.local"));
        Storage storage = config.gcsStorage(props);
        GcsLocalSigning signing = config.gcsLocalSigning(props);
        return new GcsServiceImpl(storage, props, signing);
    }

    private static byte[] createTinyPng() throws IOException {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static byte[] createSimplePdf() throws IOException {
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static final class DelayingGcsHttpServer implements AutoCloseable {
        private final String bucket;
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        private final AtomicInteger listCalls = new AtomicInteger();
        private final AtomicInteger uploadCalls = new AtomicInteger();

        volatile long metaDelayMs = 0L;
        volatile long uploadDelayMs = 0L;
        volatile long listDelayMs = 0L;
        volatile long deleteDelayMs = 0L;
        volatile boolean listReturn503 = false;
        volatile int streamTrickleChunks = 0;
        volatile long streamTrickleChunkDelayMs = 0L;

        DelayingGcsHttpServer(String bucket) throws IOException {
            this.bucket = bucket;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.setExecutor(executor);
            this.server.createContext("/", this::handle);
            this.server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getRawQuery();
            String method = ex.getRequestMethod();
            try {
                // Upload
                if (path.startsWith("/upload/storage/v1/b/" + bucket + "/o")) {
                    uploadCalls.incrementAndGet();
                    sleepQuietly(uploadDelayMs);
                    ex.getRequestBody().readAllBytes();
                    sendJson(ex, 200, "{\"kind\":\"storage#object\",\"bucket\":\"" + bucket + "\",\"name\":\"ok\",\"size\":\"4\"}");
                    return;
                }
                // List
                if (path.equals("/storage/v1/b/" + bucket + "/o") && "GET".equals(method)) {
                    listCalls.incrementAndGet();
                    sleepQuietly(listDelayMs);
                    if (listReturn503) {
                        sendJson(ex, 503, "{\"error\":{\"code\":503,\"message\":\"Backend Error\"}}");
                        return;
                    }
                    sendJson(ex, 200, "{\"kind\":\"storage#objects\",\"items\":[]}");
                    return;
                }
                // Delete
                String metaPrefix = "/storage/v1/b/" + bucket + "/o/";
                if (path.startsWith(metaPrefix) && "DELETE".equals(method)) {
                    sleepQuietly(deleteDelayMs);
                    ex.sendResponseHeaders(204, -1);
                    ex.close();
                    return;
                }
                // Metadata or Download
                String downloadPrefix = "/download/storage/v1/b/" + bucket + "/o/";
                if ((path.startsWith(metaPrefix) || path.startsWith(downloadPrefix)) && "GET".equals(method)) {
                    String prefix = path.startsWith(downloadPrefix) ? downloadPrefix : metaPrefix;
                    String objectName = java.net.URLDecoder.decode(path.substring(prefix.length()), StandardCharsets.UTF_8);
                    byte[] data = objects.get(objectName);
                    if (data == null) {
                        sendJson(ex, 404, "{\"error\":{\"code\":404,\"message\":\"Not Found\"}}");
                        return;
                    }
                    boolean isMedia = path.startsWith(downloadPrefix) || (query != null && query.contains("alt=media"));
                    if (isMedia) {
                        if (streamTrickleChunks > 0) {
                            byte[] chunk = new byte[64];
                            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                            ex.sendResponseHeaders(200, (long) streamTrickleChunks * chunk.length);
                            try (OutputStream os = ex.getResponseBody()) {
                                for (int i = 0; i < streamTrickleChunks; i++) {
                                    os.write(chunk);
                                    os.flush();
                                    sleepQuietly(streamTrickleChunkDelayMs);
                                }
                            }
                            return;
                        }
                        ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                        ex.sendResponseHeaders(200, data.length);
                        ex.getResponseBody().write(data);
                        ex.close();
                        return;
                    }
                    sleepQuietly(metaDelayMs);
                    String json = MAPPER.writeValueAsString(Map.of(
                            "kind", "storage#object",
                            "bucket", bucket,
                            "name", objectName,
                            "generation", "42",
                            "size", String.valueOf(data.length),
                            "contentType", "application/octet-stream"));
                    sendJson(ex, 200, json);
                    return;
                }
                sendJson(ex, 404, "{\"error\":{\"code\":404,\"message\":\"Not Found\"}}");
            } catch (IOException ignored) {
                ex.close();
            }
        }

        private static void sleepQuietly(long ms) {
            if (ms <= 0L) {
                return;
            }
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }

        private static void sendJson(HttpExchange ex, int code, String json) throws IOException {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(code, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
