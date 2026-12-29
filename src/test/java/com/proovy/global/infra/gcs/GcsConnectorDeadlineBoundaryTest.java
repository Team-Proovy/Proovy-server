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
import com.google.api.client.http.AbstractInputStreamContent;
import com.google.api.client.http.GenericUrl;
import com.google.cloud.http.HttpTransportOptions;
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
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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

            assertThat(gcs.readFileBytesBounded(key, 1024 * 1024, ErrorCode.ASSET4002)).isNotEmpty();

            // 1) 메타데이터 GET이 2,000ms 지연될 때 150ms 예산으로 즉시 중단
            server.nextMetaDelayMs.set(2_000L);
            long t1 = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(150L)) {
                assertThatThrownBy(() -> gcs.readFileBytesBounded(key, 1024 * 1024, ErrorCode.ASSET4002))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.COMMON500);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1)).isLessThan(650L);
            server.nextMetaDelayMs.set(0L);

            // The deadline must interrupt an active body read while the peer still sends data.
            server.streamTrickleChunks = 80;
            server.streamTrickleChunkDelayMs = 30L;
            long t2 = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(650L)) {
                assertThatThrownBy(() -> gcs.readFileBytesBounded(key, 1024 * 1024, ErrorCode.ASSET4002))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.COMMON500);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2)).isLessThan(1_400L);
            assertThat(server.trickleChunksSent.get()).isPositive();
            server.streamTrickleChunks = 0;

            // Delay the first metadata response only. Blob.exists() also issues a metadata GET.
            server.nextMetaDelayMs.set(1_250L);
            server.mediaDelayMs = 4_000L;
            int mediaCallsBefore = server.mediaCalls.get();
            long t2b = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(2_200L)) {
                assertThatThrownBy(() -> gcs.readFileBytesBounded(key, 1024 * 1024, ErrorCode.ASSET4002))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.COMMON500);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2b)).isLessThan(2_950L);
            assertThat(server.mediaCalls.get()).isGreaterThan(mediaCallsBefore);
            server.mediaDelayMs = 0L;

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
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t3)).isLessThan(650L);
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
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t4)).isLessThan(650L);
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
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t5)).isLessThan(650L);
            assertThat(server.listCalls.get()).isBetween(1, 2);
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
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t6)).isLessThan(650L);
        } finally {
            server.close();
        }
    }

    @Test
    void realGcsTransportCancelsTrickleHeadersAndLargeBlockedUploadExceedingSocketSendBufferAtAbsoluteDeadline()
            throws Exception {
        try (var server = new RawTcpFaultServer(RawTcpFaultServer.Mode.TRICKLE_HEADERS)) {
            GcsServiceImpl gcs = createRealGcsService(server.baseUrl());
            long startList = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(500L)) {
                assertThatThrownBy(() -> gcs.listObjectsPage("users/", "tok-keep", 200))
                        .isInstanceOf(BusinessException.class);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startList)).isLessThan(1_250L);
            assertThat(server.headerRequests.get()).isEqualTo(1);

            long startMeta = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(500L)) {
                assertThatThrownBy(() -> gcs.readFileBytesBounded(
                        "users/1/notes/10/confirmed/uuid-trickle_hdr.pdf", 1024 * 1024, ErrorCode.ASSET4002))
                        .isInstanceOf(BusinessException.class);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startMeta)).isLessThan(1_250L);
            assertThat(server.headerRequests.get()).isEqualTo(2);
        }

        // Start at the resumable PUT transport boundary, with no SDK session setup in its budget.
        try (var server = new RawTcpFaultServer(RawTcpFaultServer.Mode.BLOCKED_UPLOAD_BODY)) {
            byte[] payload = new byte[16 * 1024 * 1024];
            var put = new DeadlineAwareHttpTransport().buildRequest("PUT", server.baseUrl() + "/resumable");
            put.setContentLength(payload.length);
            put.setStreamingContent(out -> out.write(payload));

            long start = System.nanoTime();
            try (var ignored = GcsDeadlineContext.scopeBudgetMs(750L)) {
                assertThatThrownBy(put::execute)
                        .isInstanceOf(SocketTimeoutException.class);
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(500L, 1_500L);
            assertThat(server.putConnectionsObserved.get()).isEqualTo(1);
            // Read only after the caller returns. An uncanceled socket would hang or send the full body.
            server.allowBodyRead.countDown();
            assertThat(server.receivedBodyBytes.get(3, TimeUnit.SECONDS))
                    .isPositive().isLessThan(payload.length);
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

            // Warm source reads and rendering before measuring the upload deadline.
            realGcs.readFileBytesBounded(confirmedKey, 1024 * 1024, ErrorCode.ASSET4002);
            javax.imageio.ImageIO.read(new ByteArrayInputStream(pngBytes));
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
            long deadlineA = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500L);
            long startA = System.nanoTime();
            serviceA.executeClaimedThumbnailJob(
                    new ThumbnailService.ClaimedThumbnailJob(55L, 77L, "tok-a", 1, 1),
                    deadlineA,
                    System::nanoTime);
            long elapsedA = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startA);

            assertThat(elapsedA).isLessThan(2_000L);
            assertThat(server.uploadCalls.get()).isGreaterThanOrEqualTo(1);
            verify(outboxA, org.mockito.Mockito.times(2))
                    .enqueueInCurrentTx(anyString(), any(), any(LocalDateTime.class));
            verify(outboxA, never()).deleteOutboxIfNeverClaimedInCurrentTx(anyLong());
            assertThat(asset.getThumbnailObjectKey()).isNull();

            // A fast, ambiguous upload failure leaves enough budget to enqueue immediate cleanup.
            org.mockito.Mockito.clearInvocations(outboxA, jobRepoA);
            server.uploadDelayMs = 0;
            server.uploadStatus = 403;
            server.uploadCalls.set(0);
            long fastDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            serviceA.executeClaimedThumbnailJob(
                    new ThumbnailService.ClaimedThumbnailJob(55L, 77L, "tok-a", 1, 1),
                    fastDeadline, System::nanoTime);
            assertThat(server.uploadCalls.get()).isEqualTo(1);
            ArgumentCaptor<String> cleanupKeyCaptor = ArgumentCaptor.forClass(String.class);
            verify(outboxA).enqueueRequiresNewUntil(
                    cleanupKeyCaptor.capture(), eq(null), any(LocalDateTime.class), eq(fastDeadline), any());
            assertThat(cleanupKeyCaptor.getValue()).endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX);
            verify(jobRepoA).recordFailureIfOwned(
                    eq(55L), eq("tok-a"), eq(1), eq(false), anyString(), any(LocalDateTime.class), any(LocalDateTime.class));
            assertThat(asset.getThumbnailObjectKey()).isNull();
            server.uploadStatus = 200;

            // Case B: intent 기록 도중 deadline이 만료되면 외부 업로드를 아예 시작하지 않고(HTTP upload 0회)
            //         만료 후 무제한 DB 상태 갱신도 시작하지 않는다(선행 durable outbox·lease TTL 유지)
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

            GcsService gcsB = org.mockito.Mockito.spy(realGcs);
            ThumbnailService serviceB = new ThumbnailService(gcsB, assetRepoB, noteRepoB, outboxB, jobRepoB, ctxB);
            when(ctxB.getBean(ThumbnailService.class)).thenReturn(serviceB);

            serviceB.executeClaimedThumbnailJob(
                    new ThumbnailService.ClaimedThumbnailJob(56L, 77L, "tok-b", 1, 1),
                    deadlineB,
                    fakeClock::get);

            assertThat(server.uploadCalls.get()).isZero();
            verify(gcsB, never()).uploadFile(anyString(), any(), anyLong(), anyString());
            verify(outboxB).enqueueInCurrentTx(anyString(), any(), any(LocalDateTime.class));
            verify(outboxB, never()).isNeverClaimed(anyLong());
            verify(jobRepoB, never()).recordFailureIfOwned(
                    anyLong(), anyString(), any(Integer.class), any(Boolean.class), anyString(), any(), any());

            // Case C: pre-write 검사(verifyAsyncThumbnailAttemptStillValid) 도중 deadline이 만료되어도
            //         외부 업로드를 시작하지 않으며(HTTP upload 0회) 만료 후 무제한 DB 쓰기도 생략한다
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
                    .thenAnswer(inv -> {
                        fakeClockC.set(deadlineC);
                        return true;
                    });
            when(outboxC.enqueueInCurrentTx(anyString(), any(), any(LocalDateTime.class)))
                    .thenReturn(301L, 302L);
            when(outboxC.isNeverClaimed(anyLong())).thenReturn(true);
            when(jobRepoC.findByIdForUpdate(57L)).thenReturn(Optional.of(claimedJobEntity(57L, 77L, "tok-c", 1)));
            when(jobRepoC.existsActiveClaim(eq(57L), eq("tok-c"), eq(1), any(LocalDateTime.class))).thenReturn(true);

            GcsService gcsC = org.mockito.Mockito.spy(realGcs);
            ThumbnailService serviceC = new ThumbnailService(gcsC, assetRepoC, noteRepoC, outboxC, jobRepoC, ctxC);
            when(ctxC.getBean(ThumbnailService.class)).thenReturn(serviceC);

            serviceC.executeClaimedThumbnailJob(
                    new ThumbnailService.ClaimedThumbnailJob(57L, 77L, "tok-c", 1, 1),
                    deadlineC,
                    fakeClockC::get);

            assertThat(server.uploadCalls.get()).isZero();
            verify(assetRepoC).existsByIdAndStatusAndPendingThumbnailObjectKey(eq(77L), eq(AssetStatus.ACTIVE), anyString());
            verify(gcsC, never()).uploadFile(anyString(), any(), anyLong(), anyString());
            verify(jobRepoC, never()).recordFailureIfOwned(
                    anyLong(), anyString(), any(Integer.class), any(Boolean.class), anyString(), any(), any());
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

    @Test
    void publicGcsTransportUsesReadInactivityTimeoutAndAllowsProgressingUploads() throws Exception {
        try (var server = new DelayingGcsHttpServer(BUCKET)) {
            Storage storage = new GcsConfig().gcsStorage(localProperties(server.baseUrl()));
            var options = (HttpTransportOptions) storage.getOptions().getTransportOptions();
            assertThat(options.getConnectTimeout()).isEqualTo(10_000);
            assertThat(options.getReadTimeout()).isEqualTo(30_000);
            var requests = options.getHttpTransportFactory().create().createRequestFactory();

            String key = "public-stream";
            server.objects.put(key, new byte[] {1});
            server.streamTrickleChunks = 20;
            server.streamTrickleChunkDelayMs = 75L;
            var mediaUrl = new GenericUrl(server.baseUrl() + "/download/storage/v1/b/" + BUCKET + "/o/" + key);
            var read = requests.buildGetRequest(mediaUrl).setReadTimeout(500).setNumberOfRetries(0);
            var download = read.execute();
            try {
                assertThat(download.getContent().readAllBytes()).hasSize(20 * 64);
            } finally {
                download.disconnect();
            }

            var uploadBody = new AbstractInputStreamContent("application/octet-stream") {
                @Override
                public long getLength() {
                    return 20L * 1024;
                }

                @Override
                public boolean retrySupported() {
                    return false;
                }

                @Override
                public java.io.InputStream getInputStream() {
                    return new ByteArrayInputStream(new byte[(int) getLength()]) {
                        @Override
                        public synchronized int read(byte[] bytes, int offset, int length) {
                            DelayingGcsHttpServer.sleepQuietly(75L);
                            return super.read(bytes, offset, Math.min(1_024, length));
                        }
                    };
                }
            };
            var uploadUrl = new GenericUrl(server.baseUrl() + "/upload/storage/v1/b/" + BUCKET + "/o");
            var write = requests.buildPostRequest(uploadUrl, uploadBody).setReadTimeout(500).setNumberOfRetries(0);
            long uploadStarted = System.nanoTime();
            var uploaded = write.execute();
            try {
                assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - uploadStarted)).isGreaterThan(500L);
                assertThat(uploaded.getStatusCode()).isEqualTo(200);
                assertThat(server.uploadBytesReceived.get()).isEqualTo(20 * 1024);
            } finally {
                uploaded.disconnect();
            }

            server.streamTrickleChunks = 0;
            server.mediaDelayMs = 2_000L;
            assertThatThrownBy(() -> requests.buildGetRequest(mediaUrl)
                    .setReadTimeout(500).setNumberOfRetries(0).execute())
                    .isInstanceOf(SocketTimeoutException.class);
        }
    }

    private static GcsServiceImpl createRealGcsService(String baseUrl) throws Exception {
        GcsConfig config = new GcsConfig();
        GcsProperties props = localProperties(baseUrl);
        return new GcsServiceImpl(config.gcsStorage(props), props, config.gcsLocalSigning(props));
    }

    private static GcsProperties localProperties(String baseUrl) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(kp.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        return new GcsProperties(
                "local-project",
                BUCKET,
                baseUrl,
                15,
                new LocalEmulator(true, "https://storage.proovy.local", null, pem, "local-signer@proovy.local"));
    }

    private static byte[] createTinyPng() throws IOException {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static final class DelayingGcsHttpServer implements AutoCloseable {
        private final String bucket;
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        private final AtomicInteger listCalls = new AtomicInteger();
        private final AtomicInteger uploadCalls = new AtomicInteger();
        private final AtomicInteger uploadBytesReceived = new AtomicInteger();
        private final AtomicInteger mediaCalls = new AtomicInteger();
        private final AtomicInteger trickleChunksSent = new AtomicInteger();

        final AtomicLong nextMetaDelayMs = new AtomicLong();
        volatile long mediaDelayMs = 0L;
        volatile int uploadStatus = 200;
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
                    uploadBytesReceived.set(ex.getRequestBody().readAllBytes().length);
                    if (uploadStatus != 200) {
                        sendJson(ex, uploadStatus, "{\"error\":{\"code\":403,\"message\":\"Test failure\"}}");
                    } else {
                        sendJson(ex, 200, "{\"kind\":\"storage#object\",\"bucket\":\"" + bucket + "\",\"name\":\"ok\",\"size\":\"4\"}");
                    }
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
                        mediaCalls.incrementAndGet();
                        if (streamTrickleChunks > 0) {
                            byte[] chunk = new byte[64];
                            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                            ex.sendResponseHeaders(200, (long) streamTrickleChunks * chunk.length);
                            try (OutputStream os = ex.getResponseBody()) {
                                for (int i = 0; i < streamTrickleChunks; i++) {
                                    os.write(chunk);
                                    os.flush();
                                    trickleChunksSent.incrementAndGet();
                                    sleepQuietly(streamTrickleChunkDelayMs);
                                }
                            }
                            return;
                        }
                        sleepQuietly(mediaDelayMs);
                        ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                        ex.sendResponseHeaders(200, data.length);
                        ex.getResponseBody().write(data);
                        ex.close();
                        return;
                    }
                    sleepQuietly(nextMetaDelayMs.getAndSet(0L));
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

    /**
     * 원시 TCP {@link java.net.ServerSocket}으로 느린 응답 헤더(trickle headers)와
     * 대용량 요청 본문을 전혀 읽지 않아 커널 송신 버퍼를 막는 피어를 재현한다.
     */
    private static final class RawTcpFaultServer implements AutoCloseable {

        enum Mode {
            TRICKLE_HEADERS,
            BLOCKED_UPLOAD_BODY
        }

        private final Mode mode;
        private final java.net.ServerSocket serverSocket;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final AtomicInteger headerRequests = new AtomicInteger();
        private final AtomicInteger putConnectionsObserved = new AtomicInteger();
        private final CountDownLatch allowBodyRead = new CountDownLatch(1);
        private final CompletableFuture<Integer> receivedBodyBytes = new CompletableFuture<>();
        private volatile boolean closed = false;

        RawTcpFaultServer(Mode mode) throws IOException {
            this.mode = mode;
            this.serverSocket = new java.net.ServerSocket();
            this.serverSocket.setReceiveBufferSize(16 * 1024);
            this.serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
            executor.submit(this::acceptLoop);
        }

        String baseUrl() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort();
        }

        private void acceptLoop() {
            while (!closed) {
                try {
                    java.net.Socket socket = serverSocket.accept();
                    executor.submit(() -> handleSocket(socket));
                } catch (IOException e) {
                    if (closed) {
                        return;
                    }
                }
            }
        }

        private void handleSocket(java.net.Socket socket) {
            try (socket) {
                if (mode == Mode.TRICKLE_HEADERS) {
                    java.io.BufferedReader reader = new java.io.BufferedReader(
                            new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                    // 요청 헤더 소비
                    String line;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        // consume
                    }
                    headerRequests.incrementAndGet();
                    OutputStream out = socket.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    // 25ms마다 헤더 한 줄씩 2,000ms 동안 전송 (헤더 종료 \r\n\r\n 미전송)
                    for (int i = 0; i < 80 && !closed; i++) {
                        Thread.sleep(25L);
                        out.write(("X-Slow-Header-" + i + ": padding\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                    }
                    return;
                }

                var in = socket.getInputStream();
                var requestHead = new ByteArrayOutputStream();
                int next;
                while ((next = in.read()) != -1 && requestHead.size() < 16_384) {
                    requestHead.write(next);
                    if (next == '\n' && requestHead.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
                        break;
                    }
                }
                if (!requestHead.toString(StandardCharsets.US_ASCII).startsWith("PUT /resumable ")) {
                    return;
                }
                putConnectionsObserved.incrementAndGet();
                if (allowBodyRead.await(5, TimeUnit.SECONDS)) {
                    socket.setSoTimeout(1_500);
                    int received = 0;
                    byte[] buffer = new byte[16 * 1024];
                    try {
                        int count;
                        while ((count = in.read(buffer)) != -1) {
                            received += count;
                        }
                    } catch (java.net.SocketException canceled) {
                        // Depending on TCP state, cancellation arrives as EOF or a reset.
                    }
                    receivedBodyBytes.complete(received);
                }
            } catch (IOException | InterruptedException failure) {
                if (mode == Mode.BLOCKED_UPLOAD_BODY) {
                    receivedBodyBytes.completeExceptionally(failure);
                }
            }
        }

        @Override
        public void close() {
            closed = true;
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            executor.shutdownNow();
        }
    }
}
