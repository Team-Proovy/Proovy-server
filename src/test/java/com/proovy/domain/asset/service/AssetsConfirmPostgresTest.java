package com.proovy.domain.asset.service;

import static com.proovy.support.db.ProductRows.ALICE;
import static com.proovy.support.db.ProductRows.ALICE_NOTE;
import static com.proovy.support.db.ProductRows.BOB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.proovy.domain.asset.dto.request.UploadUrlRequest;
import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.repository.StorageCleanupOutboxRepository;
import com.proovy.domain.note.service.NoteService;
import com.proovy.domain.storage.dto.request.BulkDeleteRequest;
import com.proovy.domain.storage.service.StorageService;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.gcs.GcsService;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import com.proovy.global.response.ErrorCode;
import com.proovy.global.util.HashUtils;
import com.proovy.support.db.PostgresTestDatabase;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 실제 Spring proxy + PlatformTransactionManager(REQUIRES_NEW) + Postgres에서
 * confirmUpload 검증 거부/일시적 오류/동시 확정 시 PENDING 행·GCS 정리 경계를 검증한다.
 */
@Tag("postgres")
@ActiveProfiles("test")
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "gcs.project-id=proovy-test",
        "gcs.bucket=proovy-local-assets",
        "gcs.endpoint=http://127.0.0.1:1",
        "jwt.secret=test-jwt-secret-test-jwt-secret-0123456789",
        "oauth.kakao.client-id=test", "oauth.kakao.client-secret=test",
        "oauth.naver.client-id=test", "oauth.naver.client-secret=test",
        "openrouter.api.key=test",
        "spring.data.redis.host=127.0.0.1", "spring.data.redis.port=1",
        "spring.task.scheduling.pool.size=1",
        "proovy.in-process-schedulers-enabled=false",
        "proovy.subscription.plan-transition-fixed-delay-ms=3600000",
        "proovy.subscription.auto-renew-fixed-delay-ms=3600000"
})
class AssetsConfirmPostgresTest {

    private static PostgresTestDatabase db;

    @BeforeAll
    static void setUp() {
        db = PostgresTestDatabase.createMigrated();
        db.runScript("db/seed/product-seed.sql");
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> db.jdbcUrl());
        registry.add("spring.datasource.username", PostgresTestDatabase::adminUser);
        registry.add("spring.datasource.password", PostgresTestDatabase::adminPassword);
    }

    @AfterAll
    static void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    @Autowired AssetsService assetsService;
    @Autowired AssetRepository assetRepository;
    @Autowired com.proovy.domain.note.repository.NoteRepository noteRepository;
    @Autowired StorageCleanupOutboxRepository outboxRepository;
    @Autowired StorageCleanupOutboxService storageCleanupOutboxService;
    @Autowired StorageService storageService;
    @Autowired NoteService noteService;
    @Autowired com.proovy.global.infra.thumbnail.ThumbnailService thumbnailService;
    @Autowired com.proovy.domain.run.snapshot.JdbcRunSnapshotSources snapshotSources;
    @Autowired MockMvc mockMvc;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    @MockitoBean GcsService gcsService;

    @org.junit.jupiter.api.BeforeEach
    void setUpDefaultGcsPageStub() {
        when(gcsService.listObjectsPage(anyString(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(), null));
    }

    @Test
    void validationRejectionCommitsRequiresNewPendingDeletionEvenWhenOuterTxRollsBack() {
        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("spoof.png")
                .fileSize(128L)
                .mimeType("image/png")
                .objectKey("users/1001/notes/2001/assets/spoof.png")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        String stagingKey = pending.getObjectKey();
        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes("not-a-png".getBytes(StandardCharsets.UTF_8), 31L));

        assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, pending.getId()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.ASSET4001);

        assertThat(assetRepository.findById(pending.getId())).isEmpty();
        InOrder order = inOrder(gcsService);
        order.verify(gcsService).readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002));
        order.verify(gcsService).deleteFile(stagingKey, 31L);
    }

    @Test
    void validationRejectionKeepsFailedRowUntilScheduledCleanupDeletesStorageObject() {
        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("orphan-retry.png")
                .fileSize(128L)
                .mimeType("image/png")
                .objectKey("users/1001/notes/2001/assets/uuid-orphan_retry.png")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        String stagingKey = pending.getObjectKey();
        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes("not-a-png".getBytes(StandardCharsets.UTF_8), 55L));
        doThrow(new BusinessException(ErrorCode.COMMON500))
                .doThrow(new BusinessException(ErrorCode.COMMON500))
                .doNothing()
                .when(gcsService).deleteFile(stagingKey, 55L);

        assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, pending.getId()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.ASSET4001);

        verify(gcsService, times(2)).deleteFile(stagingKey, 55L);
        assertThat(assetRepository.findById(pending.getId()))
                .get()
                .extracting(Asset::getStatus)
                .isEqualTo(AssetStatus.FAILED);

        // 재시도 스케줄러가 pinned generation 삭제 + 키 정리 후 FAILED 추적 행을 제거한다
        assetsService.cleanupFailedUploadAssets();

        verify(gcsService, times(3)).deleteFile(stagingKey, 55L);
        verify(gcsService).deleteFile(stagingKey);
        assertThat(assetRepository.findById(pending.getId())).isEmpty();
    }

    @Test
    void validationRejectionRetainsFailedRowUntilWriteWindowExpiryAndSweepsAfterExpiry() {
        String stagingKey = "users/1001/notes/2001/assets/uuid-unexpired_rej.png";
        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("unexpired-rej.png")
                .fileSize(128L)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().plusMinutes(10))
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes("not-a-png".getBytes(StandardCharsets.UTF_8), 61L));

        assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, pending.getId()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.ASSET4001);

        verify(gcsService).deleteFile(stagingKey, 61L);
        verify(gcsService, never()).deleteFile(stagingKey);
        Asset retained = assetRepository.findById(pending.getId()).orElseThrow();
        assertThat(retained.getStatus()).isEqualTo(AssetStatus.FAILED);
        assertThat(retained.getStagingObjectKey()).isEqualTo(stagingKey);
        assertThat(retained.getStagingGeneration()).isNull();

        // 만료 전에는 signed PUT 재업로드 가능 구간이므로 키 추적 행을 유지한다
        assetsService.cleanupFailedUploadAssets();
        verify(gcsService, never()).deleteFile(stagingKey);
        assertThat(assetRepository.findById(pending.getId())).isPresent();

        // 서명 만료 후에는 키 전체를 sweep하고 FAILED 행을 삭제한다
        jdbcTemplate.update(
                "UPDATE assets SET upload_expires_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                pending.getId());
        assetsService.cleanupFailedUploadAssets();

        verify(gcsService).deleteFile(stagingKey);
        assertThat(assetRepository.findById(pending.getId())).isEmpty();
    }

    @Test
    void transientReadFailurePreservesPendingRowAndStorageObject() {
        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("transient.png")
                .fileSize(128L)
                .mimeType("image/png")
                .objectKey("users/1001/notes/2001/assets/transient.png")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(pending.getObjectKey()), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenThrow(new BusinessException(ErrorCode.COMMON500));

        assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, pending.getId()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.COMMON500);

        assertThat(assetRepository.findById(pending.getId()))
                .get()
                .extracting(Asset::getStatus)
                .isEqualTo(AssetStatus.PENDING);
        verify(gcsService, never()).deleteFile(any());
        verify(gcsService, never()).deleteFile(any(), any());
    }

    @Test
    void concurrentActiveAssetIsPreservedWhenRejectedUploadCleanupRuns() {
        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("concurrent-active.png")
                .fileSize(128L)
                .mimeType("image/png")
                .objectKey("users/1001/notes/2001/assets/concurrent-active.png")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(pending.getObjectKey()), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenAnswer(invocation -> {
                    TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
                    requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    requiresNew.executeWithoutResult(status -> {
                        Asset locked = assetRepository.findById(pending.getId()).orElseThrow();
                        locked.confirmMetadata("a".repeat(64), 128L, null, 4, 4, 16L);
                        assetRepository.saveAndFlush(locked);
                    });
                    return new GcsService.PinnedBlobBytes("not-a-png".getBytes(StandardCharsets.UTF_8), 66L);
                });

        assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, pending.getId()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.ASSET4001);

        assertThat(assetRepository.findById(pending.getId()))
                .get()
                .extracting(Asset::getStatus)
                .isEqualTo(AssetStatus.ACTIVE);
        verify(gcsService, never()).deleteFile(pending.getObjectKey());
        verify(gcsService, never()).deleteFile(pending.getObjectKey(), 66L);
    }

    @Test
    void confirmUploadPromotesImmutableKeyAndDeletesStagingGenerationAfterCommit() throws Exception {
        BufferedImage img = new BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 32, 24);
        g.dispose();
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        ImageIO.write(img, "png", pngOut);
        byte[] png = pngOut.toByteArray();

        String stagingKey = "users/1001/notes/2001/assets/uuid-imm_ok.png";
        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("ok.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(png, 88L));

        assetsService.confirmUpload(ALICE, pending.getId());

        Asset confirmed = assetRepository.findById(pending.getId()).orElseThrow();
        assertThat(confirmed.getStatus()).isEqualTo(AssetStatus.ACTIVE);
        assertThat(confirmed.getObjectKey()).startsWith("users/1001/notes/2001/confirmed/uuid-imm-");
        assertThat(confirmed.getThumbnailObjectKey()).startsWith("users/1001/notes/2001/thumbnails/uuid-imm-");
        verify(gcsService).uploadFile(eq(confirmed.getObjectKey()), any(), eq((long) png.length), eq("image/png"));
        verify(gcsService).uploadFile(eq(confirmed.getThumbnailObjectKey()), any(), anyLong(), eq("image/jpeg"));
        verify(gcsService).deleteFile(stagingKey, 88L);
    }

    @Test
    void rollbackAfterConfirmedCopyDeletesUnreferencedConfirmedObjectAndClearsIntent() throws Exception {
        byte[] png = encodeTestPng(24, 24, Color.GREEN);
        String stagingKey = "users/1001/notes/2001/assets/uuid-rb_ok.png";
        String shaPrefix = "users/1001/notes/2001/confirmed/uuid-rb-" + HashUtils.sha256(png).substring(0, 16) + "-";

        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("rb.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(png, 91L));

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assetsService.confirmUpload(ALICE, pending.getId());
            status.setRollbackOnly();
        });

        verify(gcsService).uploadFile(org.mockito.ArgumentMatchers.argThat(k -> k.startsWith(shaPrefix)),
                any(), eq((long) png.length), eq("image/png"));
        verify(gcsService).uploadFile(org.mockito.ArgumentMatchers.argThat(k -> k.contains("/thumbnails/uuid-rb-")),
                any(), anyLong(), eq("image/jpeg"));
        verify(gcsService).deleteFile(org.mockito.ArgumentMatchers.argThat(k -> k.startsWith(shaPrefix)));
        verify(gcsService).deleteFile(org.mockito.ArgumentMatchers.argThat(k -> k.contains("/thumbnails/uuid-rb-")));

        Asset afterRollback = assetRepository.findById(pending.getId()).orElseThrow();
        assertThat(afterRollback.getStatus()).isEqualTo(AssetStatus.PENDING);
        assertThat(afterRollback.getObjectKey()).isEqualTo(stagingKey);
        assertThat(afterRollback.getPendingConfirmedObjectKey()).isNull();
        assertThat(afterRollback.getPendingThumbnailObjectKey()).isNull();
        assertThat(afterRollback.getPromotionClaimedUntil()).isNull();
    }

    @Test
    void competingGenerationRaceRejectsSecondConfirmationBeforeUploadingSecondCopy() throws Exception {
        byte[] png1 = encodeTestPng(30, 20, Color.WHITE);
        byte[] png2 = encodeTestPng(30, 20, Color.BLACK);
        String stagingKey = "users/1001/notes/2001/assets/uuid-race_ok.png";
        String sha1Prefix = "users/1001/notes/2001/confirmed/uuid-race-" + HashUtils.sha256(png1).substring(0, 16) + "-";
        String sha2Prefix = "users/1001/notes/2001/confirmed/uuid-race-" + HashUtils.sha256(png2).substring(0, 16) + "-";

        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("race.png")
                .fileSize((long) png1.length)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(
                        new GcsService.PinnedBlobBytes(png1, 101L),
                        new GcsService.PinnedBlobBytes(png2, 102L));

        var firstStartedUpload = new java.util.concurrent.CountDownLatch(1);
        var allowFirstToFinish = new java.util.concurrent.CountDownLatch(1);
        doAnswer(invocation -> {
            firstStartedUpload.countDown();
            allowFirstToFinish.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return "https://example.test/confirmed1";
        }).when(gcsService).uploadFile(org.mockito.ArgumentMatchers.argThat(k -> k.startsWith(sha1Prefix)),
                any(), eq((long) png1.length), eq("image/png"));

        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var firstFuture = executor.submit(() -> assetsService.confirmUpload(ALICE, pending.getId()));
            assertThat(firstStartedUpload.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            var secondFuture = executor.submit(() -> assetsService.confirmUpload(ALICE, pending.getId()));
            // 두 번째 스레드가 Note 잠금 대기 진입 후 첫 번째 스레드가 쓰기·커밋을 마칠 수 있도록 해제
            Thread.sleep(150);
            allowFirstToFinish.countDown();

            var firstResult = firstFuture.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(firstResult.getAssetId()).isEqualTo(pending.getId());

            assertThatThrownBy(() -> secondFuture.get(10, java.util.concurrent.TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex.getCause()).getErrorCode())
                            .isEqualTo(ErrorCode.ASSET4091));

            verify(gcsService, never()).uploadFile(org.mockito.ArgumentMatchers.argThat(k -> k.startsWith(sha2Prefix)),
                    any(), anyLong(), anyString());
            Asset finalized = assetRepository.findById(pending.getId()).orElseThrow();
            assertThat(finalized.getStatus()).isEqualTo(AssetStatus.ACTIVE);
            assertThat(finalized.getObjectKey()).startsWith(sha1Prefix);
            assertThat(finalized.getPendingConfirmedObjectKey()).isNull();

            // 선행 ACTIVE 원본과 썸네일은 outbox에 들어가지 않으며 sweep 후에도 유지된다
            assertThat(outboxRepository.findAll())
                    .extracting("objectKey")
                    .doesNotContain(finalized.getObjectKey(), finalized.getThumbnailObjectKey());
            assetsService.cleanupFailedUploadAssets();
            verify(gcsService, never()).deleteFile(finalized.getObjectKey());
            if (finalized.getThumbnailObjectKey() != null) {
                verify(gcsService, never()).deleteFile(finalized.getThumbnailObjectKey());
            }
        } finally {
            allowFirstToFinish.countDown();
            executor.shutdownNow();
            assetRepository.deleteById(pending.getId());
        }
    }

    @Test
    void successPathRetainsStagingThroughWriteWindowExpiryAndRecoversFailedGenerationDelete() throws Exception {
        byte[] png = encodeTestPng(28, 22, Color.BLUE);
        String stagingKey = "users/1001/notes/2001/assets/uuid-succ-cleanup_ok.png";

        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("succ.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().plusMinutes(10))
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(png, 111L));
        doThrow(new BusinessException(ErrorCode.COMMON500))
                .doNothing()
                .when(gcsService).deleteFile(stagingKey, 111L);

        assetsService.confirmUpload(ALICE, pending.getId());

        Asset confirmed = assetRepository.findById(pending.getId()).orElseThrow();
        assertThat(confirmed.getStatus()).isEqualTo(AssetStatus.ACTIVE);
        assertThat(confirmed.getStagingObjectKey()).isEqualTo(stagingKey);
        assertThat(confirmed.getStagingGeneration()).isEqualTo(111L);

        // 첫 scheduled 실행: 실패했던 pinned generation 111L을 재시도 삭제하되, 미만료 key 추적은 유지
        assetsService.cleanupFailedUploadAssets();
        verify(gcsService, times(2)).deleteFile(stagingKey, 111L);
        verify(gcsService, never()).deleteFile(stagingKey);

        Asset afterGenRetry = assetRepository.findById(pending.getId()).orElseThrow();
        assertThat(afterGenRetry.getStagingGeneration()).isNull();
        assertThat(afterGenRetry.getStagingObjectKey()).isEqualTo(stagingKey);

        // signed URL 만료 후 scheduled 실행: replacement 가능성까지 포함해 staging key 전체 sweep
        jdbcTemplate.update(
                "UPDATE assets SET upload_expires_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                pending.getId());
        assetsService.cleanupFailedUploadAssets();

        verify(gcsService).deleteFile(stagingKey);
        Asset afterExpirySweep = assetRepository.findById(pending.getId()).orElseThrow();
        assertThat(afterExpirySweep.getStagingObjectKey()).isNull();
        assertThat(afterExpirySweep.getStagingGeneration()).isNull();
    }

    @Test
    void uploadPolicyEndpointIsPublicAndMatchesServerValidationConstants() throws Exception {
        mockMvc.perform(get("/api/assets/upload-policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isSuccess").value(true))
                .andExpect(jsonPath("$.result.pdf.maxFileSizeBytes").value(AssetContentValidator.PDF_MAX_BYTES))
                .andExpect(jsonPath("$.result.pdf.maxPages").value(AssetContentValidator.PDF_MAX_PAGES))
                .andExpect(jsonPath("$.result.image.maxFileSizeBytes").value(AssetContentValidator.IMAGE_MAX_BYTES))
                .andExpect(jsonPath("$.result.turnAttachment.maxAttachmentsPerTurn").value(3))
                .andExpect(jsonPath("$.result.turnAttachment.maxTotalSizeBytes").value(30L * 1024 * 1024))
                .andExpect(jsonPath("$.result.turnAttachment.maxPdfPages").value(50))
                .andExpect(jsonPath("$.result.noteStorageLimitBytes").value(AssetsServiceImpl.NOTE_STORAGE_LIMIT));

        // 30MB 초과 요청도 DTO @Max가 아니라 서비스 형식별 단일 한도(ASSET4002)로 일관 거절된다
        assertThatThrownBy(() -> assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                ALICE_NOTE, "huge.pdf", "application/pdf", 35L * 1024 * 1024, AssetPurpose.NOTE_ASSET)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.ASSET4002);
    }

    @Test
    void turnAttachmentsBypassNoteStorageLimitAndAreExcludedFromStorageSearchAndCorpus() throws Exception {
        Asset bigNoteAsset = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("big-note.pdf")
                .fileSize(AssetsServiceImpl.NOTE_STORAGE_LIMIT - 2_000_000L)
                .mimeType("application/pdf")
                .objectKey("users/1001/notes/2001/confirmed/big-note.pdf")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .purpose(AssetPurpose.NOTE_ASSET)
                .build());

        try {
            when(gcsService.generatePresignedUploadUrl(anyString(), anyString(), any(Integer.class)))
                    .thenReturn("https://example.test/upload");
            // NOTE_ASSET 추가 시 512MB 초과로 거절
            assertThatThrownBy(() -> assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                    ALICE_NOTE, "overflow.pdf", "application/pdf", 5_000_000L, AssetPurpose.NOTE_ASSET)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.STORAGE4005);

            // TURN_ATTACHMENT 다중 첨부(PDF + 이미지) 모두 발급·확정 성공
            byte[] pdfBytes = createSimplePdf(2);
            byte[] png = encodeTestPng(16, 16, Color.RED);
            var turnPdfResp = assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                    ALICE_NOTE, "turn-sheet-secret.pdf", "application/pdf", (long) pdfBytes.length, AssetPurpose.TURN_ATTACHMENT));
            var turnImgResp = assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                    ALICE_NOTE, "turn-photo-secret.png", "image/png", (long) png.length, AssetPurpose.TURN_ATTACHMENT));

            Asset turnPdf = assetRepository.findById(turnPdfResp.getAssetId()).orElseThrow();
            when(gcsService.readFileBytesBoundedPinned(eq(turnPdf.getObjectKey()), anyLong(), eq(ErrorCode.ASSET4002)))
                    .thenReturn(new GcsService.PinnedBlobBytes(pdfBytes, 200L));
            var confirmedPdf = assetsService.confirmUpload(ALICE, turnPdf.getId());
            assertThat(confirmedPdf.getPurpose()).isEqualTo("TURN_ATTACHMENT");
            assertThat(confirmedPdf.getTotalPages()).isEqualTo(2);

            Asset turnImg = assetRepository.findById(turnImgResp.getAssetId()).orElseThrow();
            when(gcsService.readFileBytesBoundedPinned(eq(turnImg.getObjectKey()), anyLong(), eq(ErrorCode.ASSET4002)))
                    .thenReturn(new GcsService.PinnedBlobBytes(png, 201L));
            var confirmedImg = assetsService.confirmUpload(ALICE, turnImg.getId());
            assertThat(confirmedImg.getPurpose()).isEqualTo("TURN_ATTACHMENT");

            // 보관함 목록·검색·노트 상세·corpus 버전에 TURN_ATTACHMENT가 노출되거나 포함되지 않는다
            var storageUsage = storageService.getStorageUsage(ALICE, null);
            var note2001Storage = storageUsage.notes().stream()
                    .filter(n -> n.noteId().equals(ALICE_NOTE))
                    .findFirst()
                    .orElseThrow();
            assertThat(note2001Storage.assets())
                    .extracting("fileName")
                    .doesNotContain("turn-sheet-secret.pdf", "turn-photo-secret.png");

            var searchByTurnName = storageService.getStorageUsage(ALICE, "turn-sheet-secret");
            assertThat(searchByTurnName.notes()).isEmpty();

            var noteAssetList = noteService.getAssetList(ALICE, ALICE_NOTE, null);
            assertThat(noteAssetList.getAssets())
                    .extracting("fileName")
                    .doesNotContain("turn-sheet-secret.pdf", "turn-photo-secret.png");

            var noteDetail = noteService.getNoteDetail(ALICE, ALICE_NOTE, 0, 10);
            assertThat(noteDetail.getAssets())
                    .extracting("fileName")
                    .doesNotContain("turn-sheet-secret.pdf", "turn-photo-secret.png");

            assertThat(snapshotSources.activeAssets(ALICE_NOTE))
                    .extracting("assetId")
                    .doesNotContain(turnPdf.getId(), turnImg.getId());

            // 타 사용자(BOB)는 ALICE의 TURN_ATTACHMENT에 접근/삭제 불가
            assertThatThrownBy(() -> assetsService.getAssetDetail(BOB, turnPdf.getId()))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4031);

            assetsService.deleteAsset(ALICE, turnPdf.getId());
            assetsService.deleteAsset(ALICE, turnImg.getId());
        } finally {
            assetRepository.deleteById(bigNoteAsset.getId());
        }
    }

    @Test
    void unconfirmedPendingDeleteEnqueuesStagingKeyUntilUploadWindowExpiry() {
        String stagingKey = "users/1001/notes/2001/assets/uuid-pending-del.png";
        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("pending-del.png")
                .fileSize(128L)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().plusMinutes(10))
                .build());

        assetsService.deleteAsset(ALICE, pending.getId());

        // objectKey == stagingKey이고 stagingObjectKey가 null이어도 만료 전까지는 outbox에 대기하고 즉시 삭제하지 않는다
        verify(gcsService, never()).deleteFile(stagingKey);
        assertThat(outboxRepository.findAll())
                .extracting("objectKey")
                .contains(stagingKey);

        jdbcTemplate.update(
                "UPDATE storage_cleanup_outbox SET not_before = ? WHERE object_key = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                stagingKey);
        assetsService.cleanupFailedUploadAssets();

        verify(gcsService).deleteFile(stagingKey);
        assertThat(outboxRepository.findAll())
                .extracting("objectKey")
                .doesNotContain(stagingKey);
    }

    @Test
    void rollbackCleanupOutboxRetryDoesNotDeleteSubsequentSuccessfulConfirmation() throws Exception {
        byte[] png = encodeTestPng(20, 20, Color.CYAN);
        String stagingKey = "users/1001/notes/2001/assets/uuid-rb-retry.png";
        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("rb-retry.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(png, 401L));

        // 1차 시도: 롤백 + 즉시 삭제 실패 -> outbox에 1차 시도 고유 키가 남는다
        doThrow(new BusinessException(ErrorCode.COMMON500))
                .doNothing()
                .when(gcsService).deleteFile(anyString());

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assetsService.confirmUpload(ALICE, pending.getId());
            status.setRollbackOnly();
        });

        assertThat(outboxRepository.findAll()).isNotEmpty();

        // 2차 시도: 동일 바이트로 확정 성공 -> 다른 시도 suffix를 가진 고유 키로 ACTIVE
        var confirmed = assetsService.confirmUpload(ALICE, pending.getId());
        Asset active = assetRepository.findById(confirmed.getAssetId()).orElseThrow();
        assertThat(active.getStatus()).isEqualTo(AssetStatus.ACTIVE);
        String secondConfirmedKey = active.getObjectKey();

        // 1차 시도 outbox 재시도 실행: 1차 시도 키만 삭제되고 2차 시도 ACTIVE 키는 절대 삭제되지 않는다
        jdbcTemplate.update("UPDATE storage_cleanup_outbox SET not_before = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)));
        assetsService.cleanupFailedUploadAssets();

        verify(gcsService, never()).deleteFile(secondConfirmedKey);
        assertThat(assetRepository.findById(active.getId())).isPresent();
        assetsService.deleteAsset(ALICE, active.getId());
    }

    @Test
    void concurrentGenerateUploadUrlSerializesNote512MiBCapacityReservation() throws Exception {
        Asset baseBigAsset = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("base-495m.pdf")
                .fileSize(495L * 1024 * 1024)
                .mimeType("application/pdf")
                .objectKey("users/1001/notes/2001/confirmed/base-495m.pdf")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .purpose(AssetPurpose.NOTE_ASSET)
                .build());

        long size15MiB = 15L * 1024 * 1024;
        when(gcsService.generatePresignedUploadUrl(anyString(), anyString(), any(Integer.class)))
                .thenReturn("https://example.test/upload");

        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var ready = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<Boolean>> futures = new java.util.ArrayList<>();

        try {
            for (int i = 0; i < 2; i++) {
                final int idx = i;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                                ALICE_NOTE, "pdf-" + idx + ".pdf", "application/pdf", size15MiB, AssetPurpose.NOTE_ASSET));
                        return true;
                    } catch (BusinessException e) {
                        if (e.getErrorCode() == ErrorCode.STORAGE4005) {
                            return false;
                        }
                        throw e;
                    }
                }));
            }
            ready.await();
            start.countDown();

            int successes = 0;
            for (var f : futures) {
                if (Boolean.TRUE.equals(f.get())) {
                    successes++;
                }
            }

            assertThat(successes).isEqualTo(1);
            Long totalNoteBytes = assetRepository.sumFileSizeByNoteIdAndStatus(ALICE_NOTE, AssetStatus.PENDING)
                    + assetRepository.sumFileSizeByNoteIdAndStatus(ALICE_NOTE, AssetStatus.ACTIVE);
            assertThat(totalNoteBytes).isLessThanOrEqualTo(AssetsServiceImpl.NOTE_STORAGE_LIMIT);
        } finally {
            executor.shutdown();
            assetRepository.deleteById(baseBigAsset.getId());
        }
    }

    private static byte[] createSimplePdf(int pages) throws Exception {
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
            for (int i = 0; i < pages; i++) {
                doc.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            }
            var out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void dbPromotionClaimProtectsInFlightConfirmedObjectAndSweepsAfterExpiry() {
        String stagingKey = "users/1001/notes/2001/assets/uuid-claim_ok.png";
        String pendingConfirmed = "users/1001/notes/2001/confirmed/uuid-claim-abc.png";
        String pendingThumb = "users/1001/notes/2001/thumbnails/uuid-claim-abc_thumb.jpg";

        Asset claimed = Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("claim.png")
                .fileSize(128L)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build();
        claimed.claimPromotionIntent(pendingConfirmed, stagingKey, 301L,
                LocalDateTime.now().plusMinutes(5), pendingThumb);
        claimed = assetRepository.saveAndFlush(claimed);

        // lease가 유효한 동안은 다른 인스턴스의 reconciler가 삭제하지 않는다
        assetsService.cleanupFailedUploadAssets();
        verify(gcsService, never()).deleteFile(pendingConfirmed);
        verify(gcsService, never()).deleteFile(pendingThumb);

        // lease 만료 후에는 confirmed와 orphan thumbnail을 모두 정리하고 intent를 비운다
        jdbcTemplate.update(
                "UPDATE assets SET promotion_claimed_until = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                claimed.getId());
        assetsService.cleanupFailedUploadAssets();

        verify(gcsService).deleteFile(pendingConfirmed);
        verify(gcsService).deleteFile(pendingThumb);
        Asset cleaned = assetRepository.findById(claimed.getId()).orElseThrow();
        assertThat(cleaned.getPendingConfirmedObjectKey()).isNull();
        assertThat(cleaned.getPendingThumbnailObjectKey()).isNull();
        assertThat(cleaned.getPromotionClaimedUntil()).isNull();

        assetRepository.deleteById(claimed.getId());
    }

    @Test
    void staleConfirmWorkerCannotActivateAfterExpiredLeaseReclaimedByReconciler() throws Exception {
        byte[] png = encodeTestPng(18, 18, Color.MAGENTA);
        String stagingKey = "users/1001/notes/2001/assets/uuid-stale_lease.png";
        String shaPrefix = "users/1001/notes/2001/confirmed/uuid-stale-" + HashUtils.sha256(png).substring(0, 16) + "-";

        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("stale.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(png, 355L));

        doAnswer(invocation -> {
            // GCS 쓰기 도중 별도 커밋으로 lease가 만료되고 reconciler가 회수·정리한 상황 재현
            TransactionTemplate expireTx = new TransactionTemplate(transactionManager);
            expireTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            expireTx.executeWithoutResult(status -> jdbcTemplate.update(
                    "UPDATE assets SET promotion_claimed_until = ? WHERE id = ?",
                    java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                    pending.getId()));
            assetsService.cleanupFailedUploadAssets();
            return "https://example.test/stale";
        }).when(gcsService).uploadFile(org.mockito.ArgumentMatchers.argThat(k -> k.startsWith(shaPrefix)),
                any(), eq((long) png.length), eq("image/png"));

        assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, pending.getId()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.ASSET4091);

        Asset afterStale = assetRepository.findById(pending.getId()).orElseThrow();
        assertThat(afterStale.getStatus()).isEqualTo(AssetStatus.PENDING);
        assertThat(afterStale.getObjectKey()).isEqualTo(stagingKey);
        assetRepository.deleteById(pending.getId());
    }

    @Test
    void asyncThumbnailOutboxClaimAndLinkAreMutuallyExclusiveEvenAfterCleanupLeaseExpires() {
        Asset active = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("async-thumb.pdf")
                .fileSize(1024L)
                .mimeType("application/pdf")
                .objectKey("users/1001/notes/2001/confirmed/uuid-at_async-thumb.pdf")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .build());
        String thumbKey = "users/1001/notes/2001/thumbnails/uuid-at-12345678_thumb.jpg";

        try {
            var handle = thumbnailService.claimAsyncThumbnailSafetyHandle(active.getId(), thumbKey);
            assertThat(handle).isNotNull();
            assertThat(handle.primaryOutboxId()).isNotNull();
            assertThat(handle.followUpOutboxId()).isNotNull();

            // 1) 유효한 정리 lease 보유 중 연결 거부
            jdbcTemplate.update(
                    "UPDATE storage_cleanup_outbox SET not_before = ?, claimed_until = ?, claim_token = ? WHERE id = ?",
                    java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(10)),
                    java.sql.Timestamp.valueOf(LocalDateTime.now().plusMinutes(2)),
                    "worker-claim-token",
                    handle.primaryOutboxId());

            assertThatThrownBy(() -> thumbnailService.updateAssetThumbnail(
                    active.getId(), thumbKey, handle.primaryOutboxId(), handle.followUpOutboxId()))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);

            // 2) 정리 lease가 만료(claimed_until < now)되어도 한 번 선점된 시도는 영구히 연결 불가 (지연 GCS 삭제 워커 보호)
            jdbcTemplate.update(
                    "UPDATE storage_cleanup_outbox SET claimed_until = ? WHERE id = ?",
                    java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(5)),
                    handle.primaryOutboxId());

            assertThatThrownBy(() -> thumbnailService.updateAssetThumbnail(
                    active.getId(), thumbKey, handle.primaryOutboxId(), handle.followUpOutboxId()))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);

            Asset after = assetRepository.findById(active.getId()).orElseThrow();
            assertThat(after.getThumbnailObjectKey()).isNull();
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key = ?", thumbKey);
            assetRepository.deleteById(active.getId());
        }
    }

    @Test
    void asyncThumbnailFollowUpOutboxSweepsLateWriteAfterEarlyPrimarySweep() {
        Asset active = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("async-late.pdf")
                .fileSize(1024L)
                .mimeType("application/pdf")
                .objectKey("users/1001/notes/2001/confirmed/uuid-al_async-late.pdf")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .build());
        String thumbKey = "users/1001/notes/2001/thumbnails/uuid-al-87654321_thumb.jpg";

        try {
            var handle = thumbnailService.claimAsyncThumbnailSafetyHandle(active.getId(), thumbKey);
            assertThat(handle).isNotNull();

            // primary outbox가 지연 업로드보다 먼저 sweep 완료되어 사라진 상황
            jdbcTemplate.update(
                    "UPDATE storage_cleanup_outbox SET not_before = ? WHERE id = ?",
                    java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(5)),
                    handle.primaryOutboxId());
            assetsService.cleanupFailedUploadAssets();
            verify(gcsService, times(1)).deleteFile(thumbKey);
            assertThat(outboxRepository.findById(handle.primaryOutboxId())).isEmpty();

            // 프로세스 중단 없이 연결을 시도해도 primary가 이미 사라져 연결 불가
            assertThatThrownBy(() -> thumbnailService.updateAssetThumbnail(
                    active.getId(), thumbKey, handle.primaryOutboxId(), handle.followUpOutboxId()))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);

            // 프로세스가 중단돼도 follow-up safety outbox가 살아 있어 만기 도래 시 늦게 쓰인 객체를 수거한다
            assertThat(outboxRepository.findById(handle.followUpOutboxId())).isPresent();
            jdbcTemplate.update(
                    "UPDATE storage_cleanup_outbox SET not_before = ? WHERE id = ?",
                    java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(1)),
                    handle.followUpOutboxId());
            assetsService.cleanupFailedUploadAssets();
            verify(gcsService, times(2)).deleteFile(thumbKey);
            assertThat(outboxRepository.findById(handle.followUpOutboxId())).isEmpty();
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key = ?", thumbKey);
            assetRepository.deleteById(active.getId());
        }
    }

    @Test
    void promotionSafetyOutboxSweepsLateGcsWriteAfterReconcilerAndPreservesNextAttempt() throws Exception {
        byte[] png = encodeTestPng(22, 22, Color.ORANGE);
        String stagingKey = "users/1001/notes/2001/assets/uuid-latepromo_ok.png";
        String shaPrefix = "users/1001/notes/2001/confirmed/uuid-latepromo-" + HashUtils.sha256(png).substring(0, 16) + "-";

        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("latepromo.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(png, 601L));

        java.util.concurrent.atomic.AtomicReference<String> firstAttemptKey = new java.util.concurrent.atomic.AtomicReference<>();
        // 1차 시도: GCS 쓰기 지연 중 lease 만료 -> reconciler가 intent를 비운 뒤에도 1차 안전망 outbox는 남는다
        // (롤백 콜백이 실행되지 못하고 프로세스가 중단된 경우까지 포함해 outbox 보존 확인)
        doAnswer(invocation -> {
            String k = invocation.getArgument(0);
            if (firstAttemptKey.compareAndSet(null, k)) {
                TransactionTemplate expireTx = new TransactionTemplate(transactionManager);
                expireTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                expireTx.executeWithoutResult(status -> jdbcTemplate.update(
                        "UPDATE assets SET promotion_claimed_until = ? WHERE id = ?",
                        java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                        pending.getId()));
                assetsService.cleanupFailedUploadAssets();
                // 1차 시도의 지연 GCS 쓰기가 reconciler 이후 끝났지만, 즉시 삭제가 실패하거나 프로세스가 종료돼도 안전망이 남아야 함
                doThrow(new BusinessException(ErrorCode.COMMON500)).when(gcsService).deleteFile(k);
            }
            return "https://example.test/" + k;
        }).when(gcsService).uploadFile(org.mockito.ArgumentMatchers.argThat(k -> k.startsWith(shaPrefix)),
                any(), eq((long) png.length), eq("image/png"));

        try {
            assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, pending.getId()))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);

            String k1 = firstAttemptKey.get();
            assertThat(k1).isNotNull();
            assertThat(outboxRepository.findAll())
                    .extracting("objectKey")
                    .contains(k1);

            // 2차 시도는 고유한 k2로 ACTIVE 확정 성공
            var secondResp = assetsService.confirmUpload(ALICE, pending.getId());
            Asset active = assetRepository.findById(secondResp.getAssetId()).orElseThrow();
            assertThat(active.getStatus()).isEqualTo(AssetStatus.ACTIVE);
            String k2 = active.getObjectKey();
            assertThat(k2).isNotEqualTo(k1);

            // 이후 GCS 삭제가 복구되어 1차 안전망 outbox가 sweep될 때 k1만 수거되고 k2는 보존된다
            org.mockito.Mockito.doNothing().when(gcsService).deleteFile(k1);
            jdbcTemplate.update(
                    "UPDATE storage_cleanup_outbox SET not_before = ? WHERE object_key = ?",
                    java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(1)),
                    k1);
            assetsService.cleanupFailedUploadAssets();

            verify(gcsService, never()).deleteFile(k2);
            assertThat(outboxRepository.findAll())
                    .extracting("objectKey")
                    .doesNotContain(k1);
            assertThat(assetRepository.findById(active.getId())).isPresent();
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-latepromo%");
            assetRepository.findById(pending.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void expiredPendingReservationIsReapedAndExcludedFromNote512MiBCapacity() {
        String abandonedKey = "users/1001/notes/2001/assets/uuid-abandoned_500m.pdf";
        Asset abandoned = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("abandoned.pdf")
                .fileSize(500L * 1024 * 1024)
                .mimeType("application/pdf")
                .objectKey(abandonedKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().minusMinutes(20))
                .build());

        when(gcsService.generatePresignedUploadUrl(anyString(), anyString(), any(Integer.class)))
                .thenReturn("https://example.test/upload");

        Long newAssetId = null;
        try {
            // 500MiB 만료 PENDING이 있어도 Note 잠금 아래 자동 수거되어 새 15MiB NOTE_ASSET 발급이 성공한다
            var issued = assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                    ALICE_NOTE, "fresh-15m.pdf", "application/pdf", 15L * 1024 * 1024, AssetPurpose.NOTE_ASSET));
            newAssetId = issued.getAssetId();
            assertThat(assetRepository.findById(abandoned.getId())).isEmpty();
            verify(gcsService).deleteFile(abandonedKey);
        } finally {
            if (newAssetId != null) {
                assetRepository.deleteById(newAssetId);
            }
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key = ?", abandonedKey);
        }
    }

    @Test
    void oldPendingPdfRefreshesUpdatedAtOnActivationAndSurvivesOcrTimeoutSweep() throws Exception {
        byte[] pdfBytes = createSimplePdf(1);
        String stagingKey = "users/1001/notes/2001/assets/uuid-old_pending.pdf";
        Asset oldPending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("old-pending.pdf")
                .fileSize((long) pdfBytes.length)
                .mimeType("application/pdf")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        jdbcTemplate.update(
                "UPDATE assets SET updated_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusHours(2)),
                oldPending.getId());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(pdfBytes, 501L));

        try {
            assetsService.confirmUpload(ALICE, oldPending.getId());
            assetsService.markTimedOutOcrAsFailed();

            Asset confirmed = assetRepository.findById(oldPending.getId()).orElseThrow();
            assertThat(confirmed.getStatus()).isEqualTo(AssetStatus.ACTIVE);
            assertThat(confirmed.getOcrStatus()).isEqualTo(Asset.OcrStatus.processing);
        } finally {
            assetRepository.deleteById(oldPending.getId());
        }
    }

    @Test
    void bulkDeleteEnqueuesUnexpiredStagingKeyInOutboxAndSweepsAfterExpiry() {
        String confirmedKey = "users/1001/notes/2001/confirmed/uuid-bulk-123.png";
        String stagingKey = "users/1001/notes/2001/assets/uuid-bulk_ok.png";

        Asset asset = Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("bulk-staging.png")
                .fileSize(256L)
                .mimeType("image/png")
                .objectKey(confirmedKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .uploadExpiresAt(LocalDateTime.now().plusMinutes(10))
                .build();
        asset.claimPromotionIntent(null, stagingKey, null, null, null);
        asset = assetRepository.saveAndFlush(asset);

        storageService.bulkDeleteAssets(ALICE, new BulkDeleteRequest(java.util.List.of(asset.getId())));

        // confirmedKey는 즉시 삭제되고, 미만료 stagingKey는 outbox에 남아 만료 전까지 보존된다
        verify(gcsService).deleteFile(confirmedKey);
        verify(gcsService, never()).deleteFile(stagingKey);
        assertThat(outboxRepository.findAll())
                .extracting("objectKey")
                .contains(stagingKey);

        // 만료 시각 이후 reconciler 실행 시 stagingKey 삭제 및 outbox 정리
        jdbcTemplate.update(
                "UPDATE storage_cleanup_outbox SET not_before = ? WHERE object_key = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                stagingKey);
        assetsService.cleanupFailedUploadAssets();

        verify(gcsService).deleteFile(stagingKey);
        assertThat(outboxRepository.findAll())
                .extracting("objectKey")
                .doesNotContain(stagingKey);
    }

    @Test
    void continuousReconciliationSweepsLateOrphansAfterLastOutboxSweepWithGenerationMatch() {
        storageCleanupOutboxService.resetReconcileCursor();
        String activeConfirmed = "users/1001/notes/2001/confirmed/uuid-rec-active_ok.png";
        String activeThumb = "users/1001/notes/2001/thumbnails/uuid-rec-active_t2_thumb.jpg";
        String inFlightConfirmed = "users/1001/notes/2001/confirmed/uuid-rec-inflight_ok.png";
        String stagingKey = "users/1001/notes/2001/assets/uuid-rec-stage_ok.png";
        String legacyUnlinkedThumb = "users/1001/notes/2001/thumbnails/550e8400-e29b-41d4-a716-446655440000_thumb.jpg";
        String lateOrphanConfirmed = "users/1001/notes/2001/confirmed/uuid-rec-late1_ok.png";
        String lateOrphanThumb = "users/1001/notes/2001/thumbnails/uuid-rec-late2_t2_thumb.jpg";
        String transientFailOrphan = "users/1001/notes/2001/confirmed/uuid-rec-late3_ok.png";

        Asset active = Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("rec-active.png")
                .fileSize(256L)
                .mimeType("image/png")
                .objectKey(activeConfirmed)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .build();
        active.updateThumbnail(activeThumb);
        active = assetRepository.saveAndFlush(active);

        Asset inFlight = Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("rec-inflight.png")
                .fileSize(256L)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build();
        inFlight.claimPromotionIntent(inFlightConfirmed, stagingKey, 700L, LocalDateTime.now().plusMinutes(5), null);
        inFlight = assetRepository.saveAndFlush(inFlight);

        java.time.Instant now = java.time.Instant.now();
        when(gcsService.listObjectsPage("users/", null, StorageCleanupOutboxService.RECONCILE_PAGE_SIZE))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(
                        new GcsService.ListedBlob(activeConfirmed, 701L, now),
                        new GcsService.ListedBlob(activeThumb, 702L, now),
                        new GcsService.ListedBlob(inFlightConfirmed, 703L, now),
                        new GcsService.ListedBlob(stagingKey, 704L, now),
                        new GcsService.ListedBlob(legacyUnlinkedThumb, 708L, now),
                        new GcsService.ListedBlob(lateOrphanConfirmed, 705L, now),
                        new GcsService.ListedBlob(lateOrphanThumb, 706L, now),
                        new GcsService.ListedBlob(transientFailOrphan, 707L, now)
                ), null));
        doThrow(new BusinessException(ErrorCode.COMMON500))
                .when(gcsService).deleteFile(transientFailOrphan, 707L);

        try {
            assetsService.cleanupFailedUploadAssets();

            // 마지막 outbox sweep 이후 콜백 없이 남은 늦은 tracked 승격·썸네일 고아 객체를 generation-match로 수거한다
            verify(gcsService).deleteFile(lateOrphanConfirmed, 705L);
            verify(gcsService).deleteFile(lateOrphanThumb, 706L);
            verify(gcsService).deleteFile(transientFailOrphan, 707L);

            // ACTIVE 원본/썸네일, 진행 중 intent, staging, 그리고 구 배포본 레거시 네임스페이스(_thumb.jpg)는 절대 삭제하지 않는다
            verify(gcsService, never()).deleteFile(activeConfirmed);
            verify(gcsService, never()).deleteFile(activeConfirmed, 701L);
            verify(gcsService, never()).deleteFile(activeThumb);
            verify(gcsService, never()).deleteFile(activeThumb, 702L);
            verify(gcsService, never()).deleteFile(inFlightConfirmed);
            verify(gcsService, never()).deleteFile(inFlightConfirmed, 703L);
            verify(gcsService, never()).deleteFile(stagingKey);
            verify(gcsService, never()).deleteFile(stagingKey, 704L);
            verify(gcsService, never()).deleteFile(legacyUnlinkedThumb);
            verify(gcsService, never()).deleteFile(legacyUnlinkedThumb, 708L);

            // 일시적 삭제 실패 고아 객체는 동일 generation으로 outbox에 영속 등록되어 후속 재시도된다
            var queued = outboxRepository.findAll().stream()
                    .filter(o -> transientFailOrphan.equals(o.getObjectKey()))
                    .toList();
            assertThat(queued).hasSize(1);
            assertThat(queued.get(0).getGeneration()).isEqualTo(707L);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key = ?", transientFailOrphan);
            assetRepository.deleteById(active.getId());
            assetRepository.deleteById(inFlight.getId());
        }
    }

    @Test
    void uncertainConfirmedUploadPreservesDelayedSafetyOutboxEvenWhenRollbackDeleteReturnsNormally() throws Exception {
        byte[] png = encodeTestPng(20, 20, Color.CYAN);
        String stagingKey = "users/1001/notes/2001/assets/uuid-uncertain_ok.png";
        String shaPrefix = "users/1001/notes/2001/confirmed/uuid-uncertain-" + HashUtils.sha256(png).substring(0, 16) + "-";

        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("uncertain.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(png, 811L));

        java.util.concurrent.atomic.AtomicReference<String> firstKeyRef = new java.util.concurrent.atomic.AtomicReference<>();
        doAnswer(inv -> {
            String k = inv.getArgument(0);
            if (firstKeyRef.compareAndSet(null, k)) {
                // 원격 GCS에 요청은 전송됐으나 클라이언트에서 불명확한 네트워크 오류 발생
                throw new BusinessException(ErrorCode.COMMON500);
            }
            return "https://example.test/" + k;
        }).when(gcsService).uploadFile(org.mockito.ArgumentMatchers.argThat(k -> k.startsWith(shaPrefix)),
                any(), eq((long) png.length), eq("image/png"));

        try {
            assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, pending.getId()))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.COMMON500);

            String k1 = firstKeyRef.get();
            assertThat(k1).isNotNull();
            // 롤백 콜백에서 즉시 deleteFile(k1)이 정상(404) 반환했더라도 지연 안전망 outbox 행은 보존되어야 한다
            verify(gcsService, times(1)).deleteFile(k1);
            var preserved = outboxRepository.findAll().stream()
                    .filter(o -> k1.equals(o.getObjectKey()))
                    .toList();
            assertThat(preserved).hasSize(1);
            assertThat(preserved.get(0).getNotBefore()).isAfter(LocalDateTime.now().plusMinutes(1));

            // 재시도는 새로운 k2로 ACTIVE 성공하고, 추후 k1 안전망 만기 시 k1만 수거되며 k2는 보존된다
            var retryResp = assetsService.confirmUpload(ALICE, pending.getId());
            Asset active = assetRepository.findById(retryResp.getAssetId()).orElseThrow();
            assertThat(active.getStatus()).isEqualTo(AssetStatus.ACTIVE);
            String k2 = active.getObjectKey();
            assertThat(k2).isNotEqualTo(k1);

            jdbcTemplate.update(
                    "UPDATE storage_cleanup_outbox SET not_before = ? WHERE object_key = ?",
                    java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(1)),
                    k1);
            assetsService.cleanupFailedUploadAssets();

            verify(gcsService, times(2)).deleteFile(k1);
            verify(gcsService, never()).deleteFile(k2);
            assertThat(outboxRepository.findAll()).extracting("objectKey").doesNotContain(k1);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-uncertain%");
            assetRepository.findById(pending.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void imageThumbnailFallbackPreservesUnreferencedThumbnailSafetyOutbox() throws Exception {
        byte[] png = encodeTestPng(24, 24, Color.YELLOW);
        String stagingKey = "users/1001/notes/2001/assets/uuid-fallback_ok.png";
        String confirmedPrefix = "users/1001/notes/2001/confirmed/uuid-fallback-" + HashUtils.sha256(png).substring(0, 16) + "-";

        Asset pending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("fallback.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(png, 822L));
        when(gcsService.uploadFile(org.mockito.ArgumentMatchers.argThat(k -> k.startsWith(confirmedPrefix)),
                any(), eq((long) png.length), eq("image/png")))
                .thenReturn("https://example.test/confirmed");
        // 동기 이미지 썸네일 업로드 시 불명확한 오류 발생 -> 확정 원본 fallback 커밋
        doThrow(new BusinessException(ErrorCode.COMMON500))
                .when(gcsService).uploadFile(org.mockito.ArgumentMatchers.argThat(k -> k.contains("/thumbnails/uuid-fallback-")),
                        any(), anyLong(), eq("image/jpeg"));

        try {
            var resp = assetsService.confirmUpload(ALICE, pending.getId());
            Asset active = assetRepository.findById(resp.getAssetId()).orElseThrow();
            String confirmedKey = active.getObjectKey();
            String expectedUnreferencedThumbKey = ThumbnailService.generateTrackedThumbnailS3Key(confirmedKey, null);

            assertThat(active.getStatus()).isEqualTo(AssetStatus.ACTIVE);
            assertThat(active.getThumbnailObjectKey()).isEqualTo(confirmedKey);

            // confirmed 안전망은 제거되었지만, fallback으로 미참조된 썸네일 키의 안전망 outbox는 남아 있어야 한다
            assertThat(outboxRepository.findAll()).extracting("objectKey")
                    .doesNotContain(confirmedKey)
                    .contains(expectedUnreferencedThumbKey);

            // 만기 도래 시 미참조 썸네일 키만 수거되고 ACTIVE 원본은 보존된다
            jdbcTemplate.update(
                    "UPDATE storage_cleanup_outbox SET not_before = ? WHERE object_key = ?",
                    java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(1)),
                    expectedUnreferencedThumbKey);
            assetsService.cleanupFailedUploadAssets();

            verify(gcsService).deleteFile(expectedUnreferencedThumbKey);
            verify(gcsService, never()).deleteFile(confirmedKey);
            assertThat(outboxRepository.findAll()).extracting("objectKey")
                    .doesNotContain(expectedUnreferencedThumbKey);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-fallback%");
            assetRepository.findById(pending.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void asyncThumbnailCommitResponseLossPreservesActiveThumbnailWithoutDirectDelete() throws Exception {
        byte[] png = encodeTestPng(30, 30, Color.PINK);
        String confirmedKey = "users/1001/notes/2001/confirmed/uuid-commitloss_ok.png";
        Asset active = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("commitloss.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(confirmedKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .build());

        when(gcsService.readFileBytesBounded(eq(confirmedKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(png);

        java.util.concurrent.atomic.AtomicReference<String> committedThumbRef = new java.util.concurrent.atomic.AtomicReference<>();
        org.springframework.context.ApplicationContext fakeCtx = org.mockito.Mockito.mock(
                org.springframework.context.ApplicationContext.class);
        ThumbnailService commitLossProxy = org.mockito.Mockito.mock(ThumbnailService.class);
        when(fakeCtx.getBean(ThumbnailService.class)).thenReturn(commitLossProxy);

        when(commitLossProxy.claimAsyncThumbnailSafetyHandle(eq(active.getId()), anyString()))
                .thenAnswer(inv -> thumbnailService.claimAsyncThumbnailSafetyHandle(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> {
            Long id = inv.getArgument(0);
            String tKey = inv.getArgument(1);
            Long pId = inv.getArgument(2);
            Long fId = inv.getArgument(3);
            // 실제 DB 트랜잭션이 ACTIVE 썸네일 연결과 안전망 제거를 커밋 완료한 직후 응답 유실 예외를 던진다
            thumbnailService.updateAssetThumbnail(id, tKey, pId, fId);
            committedThumbRef.set(tKey);
            throw new org.springframework.transaction.TransactionSystemException("Simulated commit response loss");
        }).when(commitLossProxy).updateAssetThumbnail(eq(active.getId()), anyString(), any(), any());

        ThumbnailService runner = new ThumbnailService(
                gcsService, assetRepository, noteRepository, storageCleanupOutboxService, fakeCtx);

        try {
            runner.generateThumbnailAsync(active.getId(), confirmedKey, "image/png");

            String committedThumbKey = committedThumbRef.get();
            assertThat(committedThumbKey).isNotNull();
            Asset reloaded = assetRepository.findById(active.getId()).orElseThrow();
            assertThat(reloaded.getThumbnailObjectKey()).isEqualTo(committedThumbKey);

            // 커밋 응답 유실 catch 경로는 절대 직접 deleteFile을 호출하면 안 된다
            verify(gcsService, never()).deleteFile(committedThumbKey);

            // 후속 outbox sweep과 버킷 대조 역시 DB ACTIVE 참조를 확인하고 객체를 보존해야 한다
            when(gcsService.listObjectsPage("users/", null, StorageCleanupOutboxService.RECONCILE_PAGE_SIZE))
                    .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(
                            new GcsService.ListedBlob(committedThumbKey, 888L, java.time.Instant.now())), null));
            assetsService.cleanupFailedUploadAssets();

            verify(gcsService, never()).deleteFile(committedThumbKey);
            verify(gcsService, never()).deleteFile(committedThumbKey, 888L);
            assertThat(outboxRepository.findAll()).extracting("objectKey").doesNotContain(committedThumbKey);
        } finally {
            String tKey = committedThumbRef.get();
            if (tKey != null) {
                jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key = ?", tKey);
            }
            assetRepository.deleteById(active.getId());
        }
    }

    @Test
    void confirmUploadCrossingGraceBoundaryWithLargerActualSizeDoesNotSelfReapOrDeadlock() throws Exception {
        byte[] png = encodeTestPng(32, 32, Color.GRAY);
        assertThat(png.length).isGreaterThan(10);

        String abandonedKey = "users/1001/notes/2001/assets/uuid-grace-abandoned_500m.pdf";
        Asset abandonedSibling = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("abandoned-sibling.pdf")
                .fileSize(500L * 1024 * 1024)
                .mimeType("application/pdf")
                .objectKey(abandonedKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().minusMinutes(20))
                .build());

        String stagingKey = "users/1001/notes/2001/assets/uuid-grace-self_ok.png";
        // 유예 만료 400ms 직전인 PENDING NOTE_ASSET (예약 크기 10B < 실제 PNG 크기)
        Asset boundaryPending = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("grace-self.png")
                .fileSize(10L)
                .mimeType("image/png")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .purpose(AssetPurpose.NOTE_ASSET)
                .uploadExpiresAt(LocalDateTime.now().minusMinutes(15).plusSeconds(2))
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenAnswer(inv -> {
                    // 읽기/검증 도중 실제 시계가 uploadExpiresAt + 15분 유예 경계를 통과한다
                    Thread.sleep(2300L);
                    return new GcsService.PinnedBlobBytes(png, 833L);
                });

        try {
            var resp = assetsService.confirmUpload(ALICE, boundaryPending.getId());

            Asset confirmed = assetRepository.findById(resp.getAssetId()).orElseThrow();
            assertThat(confirmed.getStatus()).isEqualTo(AssetStatus.ACTIVE);
            assertThat(confirmed.getFileSize()).isEqualTo((long) png.length);
            // 동일 노트의 만료 형제 예약은 정상 수거되면서도, 자기 행은 수거/교착 없이 확정 완료된다
            assertThat(assetRepository.findById(abandonedSibling.getId())).isEmpty();
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key = ?", abandonedKey);
            assetRepository.findById(abandonedSibling.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            assetRepository.findById(boundaryPending.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void concurrentAsyncThumbnailRetriesEnforceAttemptOwnershipAndEnqueueReplacedThumbnail() {
        Asset active = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("thumb-own.pdf")
                .fileSize(1024L)
                .mimeType("application/pdf")
                .objectKey("users/1001/notes/2001/confirmed/uuid-own_thumb.pdf")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .build());
        String thumbA = "users/1001/notes/2001/thumbnails/uuid-own-aaaa1111_thumb.jpg";
        String thumbB = "users/1001/notes/2001/thumbnails/uuid-own-bbbb2222_thumb.jpg";
        String thumbC = "users/1001/notes/2001/thumbnails/uuid-own-cccc3333_thumb.jpg";

        try {
            var handleA = thumbnailService.claimAsyncThumbnailSafetyHandle(active.getId(), thumbA);
            var handleB = thumbnailService.claimAsyncThumbnailSafetyHandle(active.getId(), thumbB);
            assertThat(handleA).isNotNull();
            assertThat(handleB).isNotNull();

            // 후발 시도 B가 pendingThumbnailObjectKey를 대체했으므로 선발 시도 A의 연결은 거부되고 B의 표식을 지우지 않는다
            assertThatThrownBy(() -> thumbnailService.updateAssetThumbnail(
                    active.getId(), thumbA, handleA.primaryOutboxId(), handleA.followUpOutboxId()))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);

            Asset afterARejected = assetRepository.findById(active.getId()).orElseThrow();
            assertThat(afterARejected.getThumbnailObjectKey()).isNull();
            assertThat(afterARejected.getPendingThumbnailObjectKey()).isEqualTo(thumbB);

            // 시도 B는 정상 연결되고 pending 표식을 정리한다
            thumbnailService.updateAssetThumbnail(
                    active.getId(), thumbB, handleB.primaryOutboxId(), handleB.followUpOutboxId());
            Asset afterB = assetRepository.findById(active.getId()).orElseThrow();
            assertThat(afterB.getThumbnailObjectKey()).isEqualTo(thumbB);
            assertThat(afterB.getPendingThumbnailObjectKey()).isNull();

            // 후속 재시도 C가 기존 썸네일 B를 교체하면 같은 트랜잭션에서 B를 outbox에 수거 등록한다
            var handleC = thumbnailService.claimAsyncThumbnailSafetyHandle(active.getId(), thumbC);
            thumbnailService.updateAssetThumbnail(
                    active.getId(), thumbC, handleC.primaryOutboxId(), handleC.followUpOutboxId());

            Asset afterC = assetRepository.findById(active.getId()).orElseThrow();
            assertThat(afterC.getThumbnailObjectKey()).isEqualTo(thumbC);
            assertThat(afterC.getPendingThumbnailObjectKey()).isNull();
            verify(gcsService).deleteFile(thumbB);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key IN (?, ?, ?)",
                    thumbA, thumbB, thumbC);
            assetRepository.deleteById(active.getId());
        }
    }

    @Test
    void preWriteFenceAbortsAsyncThumbnailBeforeGcsUploadWhenSafetyOutboxWasAlreadyClaimed() throws Exception {
        byte[] png = encodeTestPng(16, 16, Color.BLUE);
        String confirmedKey = "users/1001/notes/2001/confirmed/uuid-fence_ok.png";
        Asset active = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("fence.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(confirmedKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .build());

        when(gcsService.readFileBytesBounded(eq(confirmedKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(png);

        java.util.concurrent.atomic.AtomicReference<String> fencedThumbKeyRef = new java.util.concurrent.atomic.AtomicReference<>();
        org.springframework.context.ApplicationContext fakeCtx = org.mockito.Mockito.mock(
                org.springframework.context.ApplicationContext.class);
        ThumbnailService fenceProxy = org.mockito.Mockito.mock(ThumbnailService.class);
        when(fakeCtx.getBean(ThumbnailService.class)).thenReturn(fenceProxy);
        when(fenceProxy.claimAsyncThumbnailSafetyHandle(eq(active.getId()), anyString()))
                .thenAnswer(inv -> {
                    String tKey = inv.getArgument(1);
                    fencedThumbKeyRef.set(tKey);
                    var h = thumbnailService.claimAsyncThumbnailSafetyHandle(inv.getArgument(0), tKey);
                    // 워커가 업로드 직전 멈춘 사이 정리 워커가 primary outbox를 먼저 선점/수거한 상황 재현
                    jdbcTemplate.update(
                            "UPDATE storage_cleanup_outbox SET not_before = ? WHERE id = ?",
                            java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(5)),
                            h.primaryOutboxId());
                    storageCleanupOutboxService.processDueOutboxItems();
                    return h;
                });

        ThumbnailService runner = new ThumbnailService(
                gcsService, assetRepository, noteRepository, storageCleanupOutboxService, fakeCtx);

        try {
            runner.generateThumbnailAsync(active.getId(), confirmedKey, "image/png");

            String tKey = fencedThumbKeyRef.get();
            assertThat(tKey).isNotNull();
            // 쓰기 직전 펜스가 차단해 GCS uploadFile 자체가 호출되지 않아야 한다
            verify(gcsService, never()).uploadFile(eq(tKey), any(), anyLong(), anyString());
            verify(fenceProxy, never()).updateAssetThumbnail(anyLong(), anyString(), any(), any());
        } finally {
            String tKey = fencedThumbKeyRef.get();
            if (tKey != null) {
                jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key = ?", tKey);
            }
            assetRepository.deleteById(active.getId());
        }
    }

    @Test
    void asyncThumbnailLateWriteAfterBothOutboxesExhaustedIsReconciledEvenWhenPendingRemainedSet() {
        storageCleanupOutboxService.resetReconcileCursor();
        String confirmedKey = "users/1001/notes/2001/confirmed/uuid-abandoned-pdf_doc.pdf";
        Asset active = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("abandoned-pdf.pdf")
                .fileSize(2048L)
                .mimeType("application/pdf")
                .objectKey(confirmedKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .build());
        String thumbKey = ThumbnailService.generateTrackedThumbnailS3Key(confirmedKey, "deadbeef");
        String liveThumbKey = ThumbnailService.generateTrackedThumbnailS3Key(confirmedKey, "cafebabe");

        try {
            // 1) 실제 claim 및 쓰기 직전 펜스 통과 상태 확인 (pendingThumbnailObjectKey + primary/followUp 2행)
            var handle = thumbnailService.claimAsyncThumbnailSafetyHandle(active.getId(), thumbKey);
            assertThat(handle).isNotNull();
            assertThat(storageCleanupOutboxService.isNeverClaimed(handle.primaryOutboxId())).isTrue();
            assertThat(storageCleanupOutboxService.isNeverClaimed(handle.followUpOutboxId())).isTrue();
            assertThat(assetRepository.existsByIdAndStatusAndPendingThumbnailObjectKey(
                    active.getId(), AssetStatus.ACTIVE, thumbKey)).isTrue();

            // 2) GCS 쓰기가 지연된 사이 두 outbox(primary + followUp)가 모두 만기 sweep되어 소진된다
            jdbcTemplate.update(
                    "UPDATE storage_cleanup_outbox SET not_before = ? WHERE id IN (?, ?)",
                    java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(5)),
                    handle.primaryOutboxId(),
                    handle.followUpOutboxId());
            assetsService.cleanupFailedUploadAssets();

            assertThat(outboxRepository.findById(handle.primaryOutboxId())).isEmpty();
            assertThat(outboxRepository.findById(handle.followUpOutboxId())).isEmpty();
            // 마지막 outbox 소진 시 pending 표식도 함께 해제된다
            assertThat(assetRepository.findById(active.getId()).orElseThrow().getPendingThumbnailObjectKey()).isNull();

            // 3) 크래시 등으로 pending 표식이 ACTIVE 행에 그대로 남아 있는 최악 경합 상태를 재현해도,
            //    연결은 여전히 ASSET4091로 영구 불가이며, 늦게 도착한 GCS 객체(gen=911)는 다음 대조에서 generation-match 수거된다
            jdbcTemplate.update(
                    "UPDATE assets SET pending_thumbnail_object_key = ? WHERE id = ?",
                    thumbKey,
                    active.getId());
            assertThatThrownBy(() -> thumbnailService.updateAssetThumbnail(
                    active.getId(), thumbKey, handle.primaryOutboxId(), handle.followUpOutboxId()))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);

            when(gcsService.listObjectsPage("users/", null, StorageCleanupOutboxService.RECONCILE_PAGE_SIZE))
                    .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(
                            new GcsService.ListedBlob(confirmedKey, 910L, java.time.Instant.now()),
                            new GcsService.ListedBlob(thumbKey, 911L, java.time.Instant.now())
                    ), null));

            assetsService.cleanupFailedUploadAssets();

            verify(gcsService).deleteFile(thumbKey, 911L);
            verify(gcsService, never()).deleteFile(confirmedKey, 910L);
            Asset afterReconcile = assetRepository.findById(active.getId()).orElseThrow();
            assertThat(afterReconcile.getPendingThumbnailObjectKey()).isNull();
            assertThat(afterReconcile.getThumbnailObjectKey()).isNull();

            // 4) 반면 안전망 outbox가 아직 살아 있는 정상 진행 중 시도(liveThumbKey)는 배경 대조가 절대 건드리지 않는다
            var liveHandle = thumbnailService.claimAsyncThumbnailSafetyHandle(active.getId(), liveThumbKey);
            assertThat(liveHandle).isNotNull();
            when(gcsService.listObjectsPage("users/", null, StorageCleanupOutboxService.RECONCILE_PAGE_SIZE))
                    .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(
                            new GcsService.ListedBlob(liveThumbKey, 912L, java.time.Instant.now())
                    ), null));
            assetsService.cleanupFailedUploadAssets();
            verify(gcsService, never()).deleteFile(liveThumbKey);
            verify(gcsService, never()).deleteFile(liveThumbKey, 912L);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key IN (?, ?)", thumbKey, liveThumbKey);
            assetRepository.deleteById(active.getId());
        }
    }

    @Test
    void continuousReconciliationBoundsPagesPerRunAndResumesFromPageCursor() {
        storageCleanupOutboxService.resetReconcileCursor();
        java.time.Instant now = java.time.Instant.now();
        String orphanPage1 = "users/1001/notes/2001/confirmed/uuid-page1_a.png";
        String orphanPage6 = "users/1001/notes/2001/thumbnails/uuid-page6-12345678_t2_thumb.jpg";

        int pageSize = StorageCleanupOutboxService.RECONCILE_PAGE_SIZE;
        when(gcsService.listObjectsPage("users/", null, pageSize))
                .thenReturn(new GcsService.ListedBlobPage(
                        java.util.List.of(new GcsService.ListedBlob(orphanPage1, 951L, now)), "tok-2"));
        when(gcsService.listObjectsPage("users/", "tok-2", pageSize))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(), "tok-3"));
        when(gcsService.listObjectsPage("users/", "tok-3", pageSize))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(), "tok-4"));
        when(gcsService.listObjectsPage("users/", "tok-4", pageSize))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(), "tok-5"));
        when(gcsService.listObjectsPage("users/", "tok-5", pageSize))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(), "tok-6"));
        when(gcsService.listObjectsPage("users/", "tok-6", pageSize))
                .thenReturn(new GcsService.ListedBlobPage(
                        java.util.List.of(new GcsService.ListedBlob(orphanPage6, 956L, now)), null));

        // 1차 주기: 최대 5페이지만 처리하고 커서(tok-6)를 보존한다 (6페이지 고아는 아직 미조회)
        storageCleanupOutboxService.reconcileOrphanStorageObjects();
        verify(gcsService).deleteFile(orphanPage1, 951L);
        verify(gcsService, never()).deleteFile(orphanPage6, 956L);

        // 2차 주기: tok-6부터 이어 읽어 6페이지 고아를 generation-match로 수거하고 커서를 초기화한다
        storageCleanupOutboxService.reconcileOrphanStorageObjects();
        verify(gcsService).deleteFile(orphanPage6, 956L);
    }

    @Test
    void legacyTokenlessPromotionIntentIsProtectedAndVersionGuardsMixedRevisionCommits() throws Exception {
        storageCleanupOutboxService.resetReconcileCursor();
        byte[] png = encodeTestPng(18, 18, Color.GREEN);
        String legacyStagingKey = "users/1001/notes/2001/assets/uuid-legorig_ok.png";
        String legacyConfirmedKey = "users/1001/notes/2001/confirmed/uuid-legorig-0123456789abcdef_ok.png";

        // 1) 구버전(edb9ae0)이 토큰/lease 없이 pending_confirmed_object_key만 선점해 진행 중인 PENDING 행 재현
        Asset legacyInFlight = Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("legorig.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(legacyStagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().minusMinutes(25))
                .build();
        legacyInFlight.claimPromotionIntent(legacyConfirmedKey, legacyStagingKey, 960L, null, null);
        legacyInFlight = assetRepository.saveAndFlush(legacyInFlight);
        Long initialVersion = legacyInFlight.getVersion();

        when(gcsService.readFileBytesBoundedPinned(eq(legacyStagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(png, 960L));
        when(gcsService.listObjectsPage("users/", null, StorageCleanupOutboxService.RECONCILE_PAGE_SIZE))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(
                        new GcsService.ListedBlob(legacyConfirmedKey, 961L, java.time.Instant.now())
                ), null));

        Asset expiredNewLease = null;
        Asset externallyCleared = null;
        try {
            // 신버전 전체 정리 주기(reconcilePendingPromotions + 만료 PENDING 수거 + 버킷 대조)는
            // 구버전 무토큰/무lease 승격을 회수/삭제하거나 @Version을 건드리지 않는다
            assetsService.cleanupFailedUploadAssets();

            verify(gcsService, never()).deleteFile(legacyConfirmedKey);
            verify(gcsService, never()).deleteFile(legacyConfirmedKey, 961L);
            Asset afterCleanup = assetRepository.findById(legacyInFlight.getId()).orElseThrow();
            assertThat(afterCleanup.getStatus()).isEqualTo(AssetStatus.PENDING);
            assertThat(afterCleanup.getPendingConfirmedObjectKey()).isEqualTo(legacyConfirmedKey);
            assertThat(afterCleanup.getVersion()).isEqualTo(initialVersion);

            // 신버전 동시 confirmUpload: 만료 유예 초과 시에도 expireSinglePendingAsset이 구버전 승격 행을 삭제하지 않는다
            Long legacyAssetId = legacyInFlight.getId();
            assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, legacyAssetId))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4006);
            assertThat(assetRepository.findById(legacyAssetId)).isPresent();
            assertThat(assetRepository.findById(legacyAssetId).orElseThrow().getPendingConfirmedObjectKey())
                    .isEqualTo(legacyConfirmedKey);

            // 유예 기간 내의 신버전 동시 confirmUpload도 구버전 승격 intent를 가로채거나 outbox에 넘기지 않고 ASSET4091 거절
            jdbcTemplate.update(
                    "UPDATE assets SET upload_expires_at = NULL WHERE id = ?",
                    legacyAssetId);
            assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, legacyAssetId))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);
            assertThat(outboxRepository.findAll()).extracting("objectKey").doesNotContain(legacyConfirmedKey);
            assertThat(assetRepository.findById(legacyAssetId).orElseThrow().getVersion()).isEqualTo(initialVersion);

            // 구버전 confirm이 원래 version 스냅샷으로 ACTIVE 전환 커밋 성공
            legacyInFlight.relocateObjectKey(legacyConfirmedKey);
            legacyInFlight.confirmMetadata(HashUtils.sha256(png), png.length, null, 18, 18, 324L);
            assetRepository.saveAndFlush(legacyInFlight);
            Asset committedLegacy = assetRepository.findById(legacyInFlight.getId()).orElseThrow();
            assertThat(committedLegacy.getStatus()).isEqualTo(AssetStatus.ACTIVE);
            assertThat(committedLegacy.getObjectKey()).isEqualTo(legacyConfirmedKey);

            // 2) 만료된 신규 lease를 reconciler가 회수할 때는 @Version을 증가시켜 구 스냅샷 낙관적 락 커밋을 차단한다
            String expiredKey = "users/1001/notes/2001/confirmed/uuid-ver-0123456789abcdef-11223344_ok.png";
            expiredNewLease = Asset.builder()
                    .userId(ALICE)
                    .noteId(ALICE_NOTE)
                    .fileName("ver.png")
                    .fileSize(128L)
                    .mimeType("image/png")
                    .objectKey("users/1001/notes/2001/assets/uuid-ver_ok.png")
                    .source(Asset.AssetSource.upload)
                    .status(AssetStatus.PENDING)
                    .build();
            expiredNewLease.claimPromotionIntent(expiredKey, "users/1001/notes/2001/assets/uuid-ver_ok.png",
                    962L, LocalDateTime.now().minusMinutes(1), null);
            expiredNewLease = assetRepository.saveAndFlush(expiredNewLease);
            Long beforeReclaimVersion = expiredNewLease.getVersion();

            assetsService.cleanupFailedUploadAssets();

            Asset afterReclaim = assetRepository.findById(expiredNewLease.getId()).orElseThrow();
            assertThat(afterReclaim.getPendingConfirmedObjectKey()).isNull();
            assertThat(afterReclaim.getVersion()).isGreaterThan(beforeReclaimVersion);

            // 3) 반대로 구버전 reconciler 등이 신버전 진행 중 pendingConfirmedObjectKey를 외부에서 지운 경우
            //    activateIfPendingAndTokenMatches는 fail-closed(0 rows)로 ACTIVE 전환을 차단한다
            String extKey = "users/1001/notes/2001/confirmed/uuid-ext-0123456789abcdef-aabbccdd_ok.png";
            externallyCleared = assetRepository.saveAndFlush(Asset.builder()
                    .userId(ALICE)
                    .noteId(ALICE_NOTE)
                    .fileName("ext.png")
                    .fileSize(128L)
                    .mimeType("image/png")
                    .objectKey("users/1001/notes/2001/assets/uuid-ext_ok.png")
                    .source(Asset.AssetSource.upload)
                    .status(AssetStatus.PENDING)
                    .build());
            final Long extId = externallyCleared.getId();
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.executeWithoutResult(status -> {
                int claimed = assetRepository.claimPromotionIntentIfAvailable(
                        extId, extKey, null, "users/1001/notes/2001/assets/uuid-ext_ok.png", 963L,
                        "tok-ext-1", LocalDateTime.now(), LocalDateTime.now().plusMinutes(5));
                assertThat(claimed).isEqualTo(1);
            });
            // 외부(예: 구버전 reconciler)가 pending_confirmed_object_key만 NULL로 지운 상황
            jdbcTemplate.update("UPDATE assets SET pending_confirmed_object_key = NULL WHERE id = ?", extId);
            Integer activatedRows = tx.execute(status -> assetRepository.activateIfPendingAndTokenMatches(
                    extId, "tok-ext-1", LocalDateTime.now(), extKey,
                    HashUtils.sha256(png), png.length, null, 18, 18, 324L));
            assertThat(activatedRows).isZero();
        } finally {
            assetRepository.findById(legacyInFlight.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            if (expiredNewLease != null) {
                assetRepository.findById(expiredNewLease.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            }
            if (externallyCleared != null) {
                assetRepository.findById(externallyCleared.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            }
        }
    }

    @Test
    void filenameWithSlashProducesCanonicalConfirmedAndTrackedThumbnailForNewAndPreIssuedStaging() throws Exception {
        storageCleanupOutboxService.resetReconcileCursor();
        byte[] png = encodeTestPng(28, 28, Color.MAGENTA);

        when(gcsService.generatePresignedUploadUrl(anyString(), anyString(), any(Integer.class)))
                .thenReturn("https://example.test/upload");

        Long newAssetId = null;
        Asset preIssued = null;
        try {
            // 1) 슬래시가 포함된 허용 파일명의 신규 발급 + 확정: staging/confirmed/thumbnail 모두 canonical 단일 leaf 생성
            var issued = assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                    ALICE_NOTE, "folder/sub/report.png", "image/png", (long) png.length, AssetPurpose.NOTE_ASSET));
            newAssetId = issued.getAssetId();
            Asset newlyIssued = assetRepository.findById(newAssetId).orElseThrow();
            assertThat(newlyIssued.getFileName()).isEqualTo("folder/sub/report.png");
            assertThat(newlyIssued.getObjectKey())
                    .matches("^users/[0-9]+/notes/[0-9]+/assets/[^/]+$");

            when(gcsService.readFileBytesBoundedPinned(eq(newlyIssued.getObjectKey()), anyLong(), eq(ErrorCode.ASSET4002)))
                    .thenReturn(new GcsService.PinnedBlobBytes(png, 970L));

            var confirmedNewResp = assetsService.confirmUpload(ALICE, newAssetId);
            Asset confirmedNew = assetRepository.findById(confirmedNewResp.getAssetId()).orElseThrow();
            assertThat(confirmedNew.getStatus()).isEqualTo(AssetStatus.ACTIVE);
            assertThat(StorageCleanupOutboxService.isConfirmedObjectKey(confirmedNew.getObjectKey())).isTrue();
            assertThat(confirmedNew.getThumbnailObjectKey())
                    .isEqualTo(ThumbnailService.generateTrackedThumbnailS3Key(confirmedNew.getObjectKey(), null))
                    .endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX)
                    .isNotEqualTo(confirmedNew.getObjectKey());
            assertThat(outboxRepository.findAll())
                    .extracting("objectKey")
                    .doesNotContain(confirmedNew.getObjectKey(), confirmedNew.getThumbnailObjectKey());

            // 2) 이미 슬래시가 포함된 상태로 발급되어 있던 기존 PENDING staging 키의 확정
            String preIssuedStaging = "users/1001/notes/2001/assets/uuid-slash_folder/report.png";
            preIssued = assetRepository.saveAndFlush(Asset.builder()
                    .userId(ALICE)
                    .noteId(ALICE_NOTE)
                    .fileName("folder/report.png")
                    .fileSize((long) png.length)
                    .mimeType("image/png")
                    .objectKey(preIssuedStaging)
                    .source(Asset.AssetSource.upload)
                    .status(AssetStatus.PENDING)
                    .build());

            when(gcsService.readFileBytesBoundedPinned(eq(preIssuedStaging), anyLong(), eq(ErrorCode.ASSET4002)))
                    .thenReturn(new GcsService.PinnedBlobBytes(png, 971L));

            var confirmedPreResp = assetsService.confirmUpload(ALICE, preIssued.getId());
            Asset confirmedPre = assetRepository.findById(confirmedPreResp.getAssetId()).orElseThrow();
            assertThat(confirmedPre.getStatus()).isEqualTo(AssetStatus.ACTIVE);
            assertThat(StorageCleanupOutboxService.isConfirmedObjectKey(confirmedPre.getObjectKey())).isTrue();
            assertThat(confirmedPre.getObjectKey())
                    .startsWith("users/1001/notes/2001/confirmed/uuid-slash-")
                    .endsWith("_folder_report.png");
            String expectedPreThumb = ThumbnailService.generateTrackedThumbnailS3Key(confirmedPre.getObjectKey(), null);
            assertThat(confirmedPre.getThumbnailObjectKey())
                    .isEqualTo(expectedPreThumb)
                    .endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX)
                    .isNotEqualTo(confirmedPre.getObjectKey());
            // 레거시 _thumb.jpg 업로드가 전혀 발생하지 않았음을 확인
            verify(gcsService, never()).uploadFile(
                    org.mockito.ArgumentMatchers.argThat(k -> k != null && k.endsWith("_thumb.jpg")
                            && !k.endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX)),
                    any(), anyLong(), anyString());

            // 3) 동일 슬래시 파일명에서 유한 sweep 이후 뒤늦게 도착한 고아 확정 원본도 canonical 경로이므로 배경 대조가 수거한다
            String lateSlashOrphanConfirmed = AssetsServiceImpl.buildConfirmedS3Key(
                    preIssuedStaging, HashUtils.sha256(png), "deadbeef");
            assertThat(StorageCleanupOutboxService.isContinuouslyReconcilableKey(lateSlashOrphanConfirmed)).isTrue();
            when(gcsService.listObjectsPage("users/", null, StorageCleanupOutboxService.RECONCILE_PAGE_SIZE))
                    .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(
                            new GcsService.ListedBlob(lateSlashOrphanConfirmed, 972L, java.time.Instant.now())
                    ), null));
            assetsService.cleanupFailedUploadAssets();
            verify(gcsService).deleteFile(lateSlashOrphanConfirmed, 972L);
        } finally {
            if (newAssetId != null) {
                assetRepository.findById(newAssetId).ifPresent(a -> assetRepository.deleteById(a.getId()));
            }
            if (preIssued != null) {
                assetRepository.findById(preIssued.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            }
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%report.png%");
        }
    }

    @Test
    void reconcileOrphanStorageObjectsRecoversFromInvalidCursorAndHonorsMidPageTimeBudget() {
        storageCleanupOutboxService.resetReconcileCursor();
        int pageSize = StorageCleanupOutboxService.RECONCILE_PAGE_SIZE;
        java.time.Instant now = java.time.Instant.now();

        // 1) 무효/만료 pageToken 조회 실패 시 커서를 null로 초기화해 다음 주기가 처음부터 진행할 수 있어야 한다
        String orphanRecovered = "users/1001/notes/2001/confirmed/uuid-cur-recover_a.png";
        when(gcsService.listObjectsPage("users/", null, pageSize))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(), "tok-expired"))
                .thenReturn(new GcsService.ListedBlobPage(
                        java.util.List.of(new GcsService.ListedBlob(orphanRecovered, 980L, now)), null));
        when(gcsService.listObjectsPage("users/", "tok-expired", pageSize))
                .thenThrow(new GcsService.InvalidPageTokenException("expired page token", null));

        storageCleanupOutboxService.reconcileOrphanStorageObjects();
        verify(gcsService, never()).deleteFile(orphanRecovered, 980L);

        // 다음 주기는 깨진 tok-expired에 머물지 않고 null(첫 페이지)로 복구해 고아를 수거한다
        storageCleanupOutboxService.reconcileOrphanStorageObjects();
        verify(gcsService).deleteFile(orphanRecovered, 980L);

        // 2) 페이지 내 순차 삭제 도중 시간 예산이 초과되면 즉시 중단하고 커서를 넘기지 않아 다음 주기에 나머지를 이어 처리한다
        storageCleanupOutboxService.resetReconcileCursor();
        String orphanSlow1 = "users/1001/notes/2001/confirmed/uuid-slow-1_a.png";
        String orphanSlow2 = "users/1001/notes/2001/confirmed/uuid-slow-2_a.png";

        when(gcsService.listObjectsPage("users/", null, pageSize))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(
                        new GcsService.ListedBlob(orphanSlow1, 981L, now),
                        new GcsService.ListedBlob(orphanSlow2, 982L, now)
                ), "tok-after-slow"))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(
                        new GcsService.ListedBlob(orphanSlow2, 982L, now)
                ), "tok-after-slow"));
        when(gcsService.listObjectsPage("users/", "tok-after-slow", pageSize))
                .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(), null));

        java.util.concurrent.atomic.AtomicLong fakeNanos = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        doAnswer(inv -> {
            fakeNanos.addAndGet(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(40L));
            return null;
        }).when(gcsService).deleteFile(orphanSlow1, 981L);

        // 20ms 예산: 첫 객체 삭제 시 모의 단조 시계가 40ms 전진해 시간 예산 초과로 두 번째 객체 삭제 및 tok-after-slow 진행을 보류한다
        storageCleanupOutboxService.reconcileOrphanStorageObjects(20L, fakeNanos::get);
        verify(gcsService, times(1)).deleteFile(orphanSlow1, 981L);
        verify(gcsService, never()).deleteFile(orphanSlow2, 982L);
        verify(gcsService, never()).listObjectsPage("users/", "tok-after-slow", pageSize);

        // The expired stage leaves its lease in place. A contender must wait for that lease to expire.
        var whileLeased = storageCleanupOutboxService.reconcileOrphanStorageObjects(2, 5_000L);
        assertThat(whileLeased.leaseAcquired()).isFalse();
        assertThat(whileLeased.deferred()).isTrue();
        verify(gcsService, never()).deleteFile(orphanSlow2, 982L);
        verify(gcsService, never()).listObjectsPage("users/", "tok-after-slow", pageSize);

        assertThat(jdbcTemplate.update("""
                UPDATE storage_reconcile_state SET lease_until = ?
                WHERE reconciler_name = ? AND page_token IS NULL AND lease_token IS NOT NULL
                """, java.sql.Timestamp.valueOf(LocalDateTime.now().minusSeconds(1)),
                StorageCleanupOutboxService.ORPHAN_RECONCILER_NAME)).isEqualTo(1);

        var recovered = storageCleanupOutboxService.reconcileOrphanStorageObjects(2, 5_000L);
        assertThat(recovered.leaseAcquired()).isTrue();
        verify(gcsService, times(1)).deleteFile(orphanSlow2, 982L);
        verify(gcsService, times(1)).listObjectsPage("users/", "tok-after-slow", pageSize);
    }

    @Test
    void legacyTokenlessPromotionSurvivesValidationRejectionBeforeAndDuringStagingRead() throws Exception {
        byte[] spoofedPdfBytes = createSimplePdf(1);

        // 1) 이미 존재하는 미만료 구버전 무토큰/무lease 승격 행: 검증 실패할 staging 세대가 있어도
        //    staging 읽기 및 cleanupRejectedUpload 전에 ASSET4091로 거절되어 표식·상태·버전·GCS가 모두 보존된다
        String preExistingStaging = "users/1001/notes/2001/assets/uuid-legrej1_bad.png";
        String preExistingLegacyConfirmed = "users/1001/notes/2001/confirmed/uuid-legrej1-0123456789abcdef_bad.png";
        Asset existingLegacy = Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("bad.png")
                .fileSize((long) spoofedPdfBytes.length)
                .mimeType("image/png")
                .objectKey(preExistingStaging)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().plusMinutes(10))
                .build();
        existingLegacy.claimPromotionIntent(preExistingLegacyConfirmed, preExistingStaging, 990L, null, null);
        existingLegacy = assetRepository.saveAndFlush(existingLegacy);
        Long existingVersion = existingLegacy.getVersion();

        // 2) 초기 조회 시점에는 무표식이었으나, staging 읽기/검증 도중 구버전(edb9ae0) 승격 intent가 동시 커밋되고
        //    현재 신버전 읽기가 위장 파일(ASSET4001)로 검증 실패하는 경우에도 fresh-row 실패 전이가 구버전 intent를 지우지 않는다
        String raceStaging = "users/1001/notes/2001/assets/uuid-legrej2_race.png";
        String raceLegacyConfirmed = "users/1001/notes/2001/confirmed/uuid-legrej2-fedcba9876543210_race.png";
        Asset concurrentTarget = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("race.png")
                .fileSize((long) spoofedPdfBytes.length)
                .mimeType("image/png")
                .objectKey(raceStaging)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().plusMinutes(10))
                .build());
        Long raceAssetId = concurrentTarget.getId();
        Long raceInitialVersion = concurrentTarget.getVersion();

        when(gcsService.readFileBytesBoundedPinned(eq(raceStaging), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenAnswer(inv -> {
                    // 구버전(edb9ae0)은 Note 잠금 없이 별도 트랜잭션으로 무토큰/무lease pending_confirmed_object_key를 기록한다
                    TransactionTemplate legacyTx = new TransactionTemplate(transactionManager);
                    legacyTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    legacyTx.executeWithoutResult(status -> jdbcTemplate.update(
                            "UPDATE assets SET pending_confirmed_object_key = ?, staging_object_key = ?, " +
                                    "staging_generation = ?, promotion_token = NULL, promotion_claimed_until = NULL " +
                                    "WHERE id = ?",
                            raceLegacyConfirmed, raceStaging, 991L, raceAssetId));
                    // 신버전이 읽은 세대는 image/png로 위장된 PDF -> ASSET4001 검증 실패 -> cleanupRejectedUpload 진입
                    return new GcsService.PinnedBlobBytes(spoofedPdfBytes, 992L);
                });

        try {
            // Case 1 검증
            Long existingId = existingLegacy.getId();
            assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, existingId))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);

            verify(gcsService, never()).readFileBytesBoundedPinned(eq(preExistingStaging), anyLong(), any());
            verify(gcsService, never()).deleteFile(preExistingStaging);
            verify(gcsService, never()).deleteFile(preExistingStaging, 990L);
            verify(gcsService, never()).deleteFile(preExistingLegacyConfirmed);
            Asset afterCase1 = assetRepository.findById(existingId).orElseThrow();
            assertThat(afterCase1.getStatus()).isEqualTo(AssetStatus.PENDING);
            assertThat(afterCase1.getPendingConfirmedObjectKey()).isEqualTo(preExistingLegacyConfirmed);
            assertThat(afterCase1.getVersion()).isEqualTo(existingVersion);

            // Case 2 검증
            assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, raceAssetId))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4001);

            verify(gcsService, never()).deleteFile(raceStaging);
            verify(gcsService, never()).deleteFile(raceStaging, 992L);
            verify(gcsService, never()).deleteFile(raceStaging, 991L);
            verify(gcsService, never()).deleteFile(raceLegacyConfirmed);
            Asset afterCase2 = assetRepository.findById(raceAssetId).orElseThrow();
            assertThat(afterCase2.getStatus()).isEqualTo(AssetStatus.PENDING);
            assertThat(afterCase2.getPendingConfirmedObjectKey()).isEqualTo(raceLegacyConfirmed);
            assertThat(afterCase2.getVersion()).isEqualTo(raceInitialVersion);
        } finally {
            assetRepository.findById(existingLegacy.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            assetRepository.findById(raceAssetId).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void preIssuedSlashKeyWithEmbeddedLineTerminatorsStaysCanonicalAndMatchesTrackedThumbnail() throws Exception {
        storageCleanupOutboxService.resetReconcileCursor();
        byte[] png = encodeTestPng(26, 26, Color.ORANGE);

        // 실제 LF(\n)가 포함된 기존 발급 중첩 staging 키 (허용 파일명 정책 통과)
        String preIssuedLfStaging = "users/1001/notes/2001/assets/uuid-lf_folder/report\nfinal.png";
        Asset preIssuedLf = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("folder/report\nfinal.png")
                .fileSize((long) png.length)
                .mimeType("image/png")
                .objectKey(preIssuedLfStaging)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(preIssuedLfStaging), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(png, 995L));

        try {
            var resp = assetsService.confirmUpload(ALICE, preIssuedLf.getId());
            Asset confirmed = assetRepository.findById(resp.getAssetId()).orElseThrow();

            assertThat(confirmed.getStatus()).isEqualTo(AssetStatus.ACTIVE);
            assertThat(confirmed.getObjectKey())
                    .startsWith("users/1001/notes/2001/confirmed/uuid-lf-")
                    .endsWith("_folder_report_final.png")
                    .doesNotContain("\n")
                    .doesNotContain("\r");
            assertThat(StorageCleanupOutboxService.isConfirmedObjectKey(confirmed.getObjectKey())).isTrue();
            assertThat(StorageCleanupOutboxService.isContinuouslyReconcilableKey(confirmed.getObjectKey())).isTrue();

            // 예약된 tracked 썸네일 키와 실제 동기 렌더링 업로드 키가 정확히 일치하며 fallback/레거시 누출이 없다
            String expectedTrackedThumb = ThumbnailService.generateTrackedThumbnailS3Key(confirmed.getObjectKey(), null);
            assertThat(confirmed.getThumbnailObjectKey())
                    .isEqualTo(expectedTrackedThumb)
                    .endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX)
                    .isNotEqualTo(confirmed.getObjectKey());
            verify(gcsService).uploadFile(eq(expectedTrackedThumb), any(), anyLong(), eq("image/jpeg"));
            verify(gcsService, never()).uploadFile(
                    org.mockito.ArgumentMatchers.argThat(k -> k != null && k.endsWith("_thumb.jpg")
                            && !k.endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX)),
                    any(), anyLong(), anyString());
            assertThat(outboxRepository.findAll())
                    .extracting("objectKey")
                    .doesNotContain(confirmed.getObjectKey(), expectedTrackedThumb);

            // CRLF(\r\n) 및 Unicode line separator(\u2028) 포함 기존 staging 키 역시 canonical /confirmed/ + scanner 대상
            String crlfAndU2028Staging = "users/1001/notes/2001/assets/uuid-crlf_dir/a\r\nb\u2028c.png";
            String lateOrphanConfirmed = AssetsServiceImpl.buildConfirmedS3Key(
                    crlfAndU2028Staging, HashUtils.sha256(png), "1234abcd");
            assertThat(lateOrphanConfirmed)
                    .startsWith("users/1001/notes/2001/confirmed/uuid-crlf-")
                    .endsWith("_dir_a__b_c.png");
            assertThat(StorageCleanupOutboxService.isContinuouslyReconcilableKey(lateOrphanConfirmed)).isTrue();

            when(gcsService.listObjectsPage("users/", null, StorageCleanupOutboxService.RECONCILE_PAGE_SIZE))
                    .thenReturn(new GcsService.ListedBlobPage(java.util.List.of(
                            new GcsService.ListedBlob(lateOrphanConfirmed, 996L, java.time.Instant.now())
                    ), null));
            assetsService.cleanupFailedUploadAssets();
            verify(gcsService).deleteFile(lateOrphanConfirmed, 996L);
        } finally {
            assetRepository.findById(preIssuedLf.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-lf%");
        }
    }

    private static byte[] encodeTestPng(int w, int h, Color color) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
}
