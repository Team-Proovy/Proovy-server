package com.proovy.domain.asset.service;

import static com.proovy.support.db.ProductRows.ALICE;
import static com.proovy.support.db.ProductRows.ALICE_NOTE;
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
    @Autowired StorageCleanupOutboxRepository outboxRepository;
    @Autowired StorageService storageService;
    @Autowired NoteService noteService;
    @Autowired MockMvc mockMvc;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    @MockitoBean GcsService gcsService;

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
        String expectedConfirmed = AssetsServiceImpl.buildConfirmedS3Key(stagingKey, HashUtils.sha256(png));
        String expectedThumb = com.proovy.global.infra.thumbnail.ThumbnailService.generateThumbnailS3Key(expectedConfirmed);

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

        verify(gcsService).uploadFile(eq(expectedConfirmed), any(), eq((long) png.length), eq("image/png"));
        verify(gcsService).uploadFile(eq(expectedThumb), any(), anyLong(), eq("image/jpeg"));
        verify(gcsService).deleteFile(expectedConfirmed);
        verify(gcsService).deleteFile(expectedThumb);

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
        String confirmed1 = AssetsServiceImpl.buildConfirmedS3Key(stagingKey, HashUtils.sha256(png1));
        String confirmed2 = AssetsServiceImpl.buildConfirmedS3Key(stagingKey, HashUtils.sha256(png2));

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

        doAnswer(invocation -> {
            // 첫 번째 요청이 durable intent를 선점한 직후, 별도 요청 트랜잭션에서 두 번째 세대가 confirmUpload에 진입한 경쟁 재현
            TransactionTemplate competingRequestTx = new TransactionTemplate(transactionManager);
            competingRequestTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThatThrownBy(() -> competingRequestTx.executeWithoutResult(
                            status -> assetsService.confirmUpload(ALICE, pending.getId())))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);
            return "https://example.test/" + confirmed1;
        }).when(gcsService).uploadFile(eq(confirmed1), any(), eq((long) png1.length), eq("image/png"));

        assetsService.confirmUpload(ALICE, pending.getId());

        verify(gcsService, never()).uploadFile(eq(confirmed2), any(), anyLong(), anyString());
        Asset finalized = assetRepository.findById(pending.getId()).orElseThrow();
        assertThat(finalized.getStatus()).isEqualTo(AssetStatus.ACTIVE);
        assertThat(finalized.getObjectKey()).isEqualTo(confirmed1);
        assertThat(finalized.getPendingConfirmedObjectKey()).isNull();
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
                .andExpect(jsonPath("$.result.turnAttachment.maxAttachmentsPerTurn").value(10))
                .andExpect(jsonPath("$.result.noteStorageLimitBytes").value(AssetsServiceImpl.NOTE_STORAGE_LIMIT));
    }

    @Test
    void turnAttachmentsBypassNoteStorageLimitAndAreExcludedFromStorageAndNoteLists() throws Exception {
        // ALICE_NOTE(2001)에 기존 NOTE_ASSET 외 512MB에 가까운 NOTE_ASSET이 있어도 TURN_ATTACHMENT(PDF+이미지 다중)는 허용·미노출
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

            // TURN_ATTACHMENT 다중 첨부(PDF + 이미지)는 512MB 한도와 무관하게 발급·확정 성공
            var turnPdfResp = assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                    ALICE_NOTE, "turn-sheet.pdf", "application/pdf", 5_000_000L, AssetPurpose.TURN_ATTACHMENT));
            var turnImgResp = assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                    ALICE_NOTE, "turn-photo.png", "image/png", 1024L, AssetPurpose.TURN_ATTACHMENT));

            byte[] png = encodeTestPng(16, 16, Color.RED);
            Asset turnImg = assetRepository.findById(turnImgResp.getAssetId()).orElseThrow();
            when(gcsService.readFileBytesBoundedPinned(eq(turnImg.getObjectKey()), anyLong(), eq(ErrorCode.ASSET4002)))
                    .thenReturn(new GcsService.PinnedBlobBytes(png, 201L));
            var confirmedImg = assetsService.confirmUpload(ALICE, turnImg.getId());
            assertThat(confirmedImg.getPurpose()).isEqualTo("TURN_ATTACHMENT");

            // 보관함·노트 자산 목록·사용량에 TURN_ATTACHMENT가 노출되거나 합산되지 않는다
            var storageUsage = storageService.getStorageUsage(ALICE, null);
            var note2001Storage = storageUsage.notes().stream()
                    .filter(n -> n.noteId().equals(ALICE_NOTE))
                    .findFirst()
                    .orElseThrow();
            assertThat(note2001Storage.assets())
                    .extracting("fileName")
                    .doesNotContain("turn-sheet.pdf", "turn-photo.png");

            var noteAssetList = noteService.getAssetList(ALICE, ALICE_NOTE, null);
            assertThat(noteAssetList.getAssets())
                    .extracting("fileName")
                    .doesNotContain("turn-sheet.pdf", "turn-photo.png");

            var noteDetail = noteService.getNoteDetail(ALICE, ALICE_NOTE, 0, 10);
            assertThat(noteDetail.getAssets())
                    .extracting("fileName")
                    .doesNotContain("turn-sheet.pdf", "turn-photo.png");

            // 정리
            assetsService.deleteAsset(ALICE, turnPdfResp.getAssetId());
            assetsService.deleteAsset(ALICE, turnImgResp.getAssetId());
        } finally {
            assetRepository.deleteById(bigNoteAsset.getId());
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
