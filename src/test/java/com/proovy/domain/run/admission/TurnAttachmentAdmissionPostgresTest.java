package com.proovy.domain.run.admission;

import static com.proovy.support.db.ProductRows.ALICE;
import static com.proovy.support.db.ProductRows.ALICE_NOTE;
import static com.proovy.support.db.ProductRows.ALICE_PDF;
import static com.proovy.support.db.ProductRows.ALICE_SECOND_NOTE;
import static com.proovy.support.db.ProductRows.BOB;
import static com.proovy.support.db.ProductRows.BOB_NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.proovy.domain.asset.dto.request.UploadUrlRequest;
import com.proovy.domain.asset.dto.response.AssetDetailResponse;
import com.proovy.domain.asset.dto.response.UploadUrlResponse;
import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.service.AssetsService;
import com.proovy.domain.asset.service.StorageCleanupOutboxService;
import com.proovy.domain.asset.service.TurnAttachmentStagingService;
import com.proovy.domain.run.brain.InternalRunRequest;
import com.proovy.domain.run.contract.BrowserRequestFingerprint;
import com.proovy.domain.run.contract.ConversationRunRequest;
import com.proovy.domain.run.coordinator.RunAssetAccessProvider;
import com.proovy.domain.run.coordinator.StorageBackedRunAssetAccessProvider;
import com.proovy.domain.run.entity.AiRun;
import com.proovy.domain.run.repository.AiRunRepository;
import com.proovy.domain.run.snapshot.RunAssetAccess;
import com.proovy.domain.run.snapshot.RunSnapshotRestorer;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.gcs.GcsService;
import com.proovy.global.response.ErrorCode;
import com.proovy.support.db.PostgresTestDatabase;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 실제 TURN_ATTACHMENT 확정 → 불투명 UUID attachmentId 발급/상세 조회 → run 접수 원자적 귀속 →
 * 삭제 가드/fail-closed/만료 TTL 정리/재전달 URL 제거 통합 검증.
 */
@Tag("postgres")
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "gcs.project-id=proovy-test",
        "gcs.bucket=proovy-local-assets",
        "gcs.endpoint=http://127.0.0.1:14443",
        "gcs.local-emulator.enabled=true",
        "gcs.local-emulator.public-base-url=https://macmini.tailnet.ts.net",
        "jwt.secret=test-jwt-secret-test-jwt-secret-0123456789",
        "oauth.kakao.client-id=test", "oauth.kakao.client-secret=test",
        "oauth.naver.client-id=test", "oauth.naver.client-secret=test",
        "openrouter.api.key=test",
        "spring.data.redis.host=127.0.0.1", "spring.data.redis.port=1",
        "spring.task.scheduling.pool.size=1",
        "proovy.subscription.plan-transition-fixed-delay-ms=3600000",
        "proovy.subscription.auto-renew-fixed-delay-ms=3600000",
        "proovy.brain.auth.mode=shared-token",
        "proovy.brain.auth.shared-token=t220-shared-token",
        "proovy.run.coordinator.enabled=false"
})
class TurnAttachmentAdmissionPostgresTest {

    @TestConfiguration
    static class AccessProviderTestConfig {
        @Bean
        RunAssetAccessProvider testRunAssetAccessProvider(JdbcTemplate jdbc, GcsService gcsService) {
            return new StorageBackedRunAssetAccessProvider(jdbc, gcsService, 15);
        }
    }

    private static PostgresTestDatabase db;
    private static String ephemeralPem;

    @BeforeAll
    static void setUp() throws Exception {
        db = PostgresTestDatabase.createMigrated();
        db.runScript("db/seed/product-seed.sql");
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        ephemeralPem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(pair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> db.jdbcUrl());
        registry.add("spring.datasource.username", PostgresTestDatabase::adminUser);
        registry.add("spring.datasource.password", PostgresTestDatabase::adminPassword);
        registry.add("gcs.local-emulator.signer-private-key-pem", () -> ephemeralPem);
    }

    @AfterAll
    static void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    @Autowired TurnAttachmentStagingService stagingService;
    @Autowired StorageCleanupOutboxService outboxService;
    @Autowired AssetsService assetsService;
    @Autowired RunAdmissionTransaction admissionTransaction;
    @Autowired AssetRepository assetRepository;
    @Autowired AiRunRepository aiRunRepository;
    @Autowired RunAssetAccessProvider accessProvider;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean GcsService gcsService;

    @Test
    void realConfirmUploadIssuesOpaqueUuidAndRollsBackOnFailure() throws Exception {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", baos);
        byte[] validPng = baos.toByteArray();

        // 1. 잘못된 파일(PNG 위장)로 confirmUpload 실패 시 PENDING/FAILED 정리 및 turn_attachment_staging 미생성 확인
        UploadUrlRequest badReq = new UploadUrlRequest(
                ALICE_NOTE, "bad.png", "image/png", 100L, AssetPurpose.TURN_ATTACHMENT);
        UploadUrlResponse badUpload = assetsService.generateUploadUrl(ALICE, badReq);
        org.mockito.Mockito.doReturn(new GcsService.PinnedBlobBytes("not-a-png".getBytes(StandardCharsets.UTF_8), 11L))
                .when(gcsService)
                .readFileBytesBoundedPinned(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.doNothing().when(gcsService)
                .deleteFile(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong());

        assertThatThrownBy(() -> assetsService.confirmUpload(ALICE, badUpload.getAssetId()))
                .isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM turn_attachment_staging WHERE asset_id = ?",
                Integer.class, badUpload.getAssetId())).isZero();
        assertThat(assetsService.getAssetDetail(ALICE, badUpload.getAssetId()).getAttachmentId()).isNull();

        // 2. 정상 confirmUpload(TURN_ATTACHMENT) → 불투명 UUID attachmentId 반환 → run 접수 → 서명 URL 발급
        UploadUrlRequest goodReq = new UploadUrlRequest(
                ALICE_NOTE, "real-turn.png", "image/png", (long) validPng.length, AssetPurpose.TURN_ATTACHMENT);
        UploadUrlResponse goodUpload = assetsService.generateUploadUrl(ALICE, goodReq);
        org.mockito.Mockito.doReturn(new GcsService.PinnedBlobBytes(validPng, 22L))
                .when(gcsService)
                .readFileBytesBoundedPinned(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.doReturn("ok").when(gcsService)
                .uploadFile(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString());

        AssetDetailResponse confirmed = assetsService.confirmUpload(ALICE, goodUpload.getAssetId());
        assertThat(confirmed.getPurpose()).isEqualTo("TURN_ATTACHMENT");
        assertThat(confirmed.getAttachmentId()).isNotNull()
                .isNotEqualTo(String.valueOf(goodUpload.getAssetId()));
        UUID issuedUuid = UUID.fromString(confirmed.getAttachmentId());

        ConversationRunRequest runReq = new ConversationRunRequest(
                UUID.randomUUID().toString(), String.valueOf(ALICE_SECOND_NOTE), "잘못된 노트 테스트", null,
                List.of(), List.of(), List.of(issuedUuid.toString()), null);
        assertThatThrownBy(() -> admissionTransaction.admit(ALICE, runReq, BrowserRequestFingerprint.of(runReq)))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .extracting(e -> ((RunAdmissionRejectedException) e).getErrorCode())
                .isEqualTo(ErrorCode.RUN4221);

        ConversationRunRequest validRunReq = new ConversationRunRequest(
                UUID.randomUUID().toString(), String.valueOf(ALICE_NOTE), "실제 confirm 첨부", null,
                List.of(), List.of(), List.of(issuedUuid.toString()), null);
        RunAdmission admitted = admissionTransaction.admit(ALICE, validRunReq, BrowserRequestFingerprint.of(validRunReq));
        jdbc.update(
                "UPDATE ai_runs SET status = 'RUNNING', attempt = 1, fence_token = 'fence-real', started_at = now() WHERE run_id = ?",
                admitted.runId());
        AiRun run = aiRunRepository.findById(admitted.runId()).orElseThrow();
        RunAssetAccess access = accessProvider.accessFor(run, null);
        assertThat(access.turnAttachmentReadUrls()).containsOnlyKeys(issuedUuid.toString());
        assertThat(access.turnAttachmentReadUrls().get(issuedUuid.toString())).contains("X-Goog-Signature=");

        jdbc.update(
                "UPDATE ai_runs SET status = 'COMPLETED', response_disposition = 'substantive', completed_at = now() WHERE run_id = ?",
                admitted.runId());
    }

    @Test
    void confirmedTurnAttachmentsPdfAndImageBindAtomicallyAndEnforceDeletionAndExpiryBoundaries() {
        Asset pdfAsset = Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .purpose(AssetPurpose.TURN_ATTACHMENT)
                .fileName("quiz.pdf")
                .fileSize(4096L)
                .mimeType("application/pdf")
                .objectKey("users/1001/notes/2001/turn-quiz.pdf")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build();
        pdfAsset.confirmMetadata("a".repeat(64), 4096L, 4, null, null, null);
        pdfAsset = assetRepository.saveAndFlush(pdfAsset);

        Asset imgAsset = Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .purpose(AssetPurpose.TURN_ATTACHMENT)
                .fileName("photo.png")
                .fileSize(2048L)
                .mimeType("image/png")
                .objectKey("users/1001/notes/2001/turn-photo.png")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build();
        imgAsset.confirmMetadata("b".repeat(64), 2048L, null, 800, 600, 480_000L);
        imgAsset = assetRepository.saveAndFlush(imgAsset);

        UUID pdfAttachmentId = stagingService.createOrGetForConfirmedTurnAttachment(pdfAsset);
        UUID imgAttachmentId = stagingService.createOrGetForConfirmedTurnAttachment(imgAsset);
        assertThat(pdfAttachmentId).isNotNull().isNotEqualTo(imgAttachmentId);

        // 상세 조회 API에서도 미귀속·미만료 UUID가 노출된다
        AssetDetailResponse detail = assetsService.getAssetDetail(ALICE, pdfAsset.getId());
        assertThat(detail.getAttachmentId()).isEqualTo(pdfAttachmentId.toString());

        // 타 사용자/타 노트에서는 이 attachmentId로 접수 거부(RUN4221)
        ConversationRunRequest bobReq = new ConversationRunRequest(
                UUID.randomUUID().toString(), String.valueOf(BOB_NOTE), "타인 첨부", null,
                List.of(), List.of(), List.of(pdfAttachmentId.toString()), null);
        assertThatThrownBy(() -> admissionTransaction.admit(BOB, bobReq, BrowserRequestFingerprint.of(bobReq)))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .extracting(e -> ((RunAdmissionRejectedException) e).getErrorCode())
                .isEqualTo(ErrorCode.RUN4221);

        ConversationRunRequest otherNoteReq = new ConversationRunRequest(
                UUID.randomUUID().toString(), String.valueOf(ALICE_SECOND_NOTE), "다른 노트 첨부", null,
                List.of(), List.of(), List.of(pdfAttachmentId.toString()), null);
        assertThatThrownBy(() -> admissionTransaction.admit(ALICE, otherNoteReq, BrowserRequestFingerprint.of(otherNoteReq)))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .extracting(e -> ((RunAdmissionRejectedException) e).getErrorCode())
                .isEqualTo(ErrorCode.RUN4221);

        // 차감 실패(RUN4021) 롤백 시 staging 귀속·메시지·run이 남지 않고 이후 잔액 충전 후 동일 UUID로 재접수 가능해야 한다
        Asset bobAsset = Asset.builder()
                .userId(BOB)
                .noteId(BOB_NOTE)
                .purpose(AssetPurpose.TURN_ATTACHMENT)
                .fileName("bob-att.png")
                .fileSize(1024L)
                .mimeType("image/png")
                .objectKey("users/1002/notes/2002/bob-att.png")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build();
        bobAsset.confirmMetadata("d".repeat(64), 1024L, null, 200, 200, 40_000L);
        bobAsset = assetRepository.saveAndFlush(bobAsset);
        UUID bobAttachmentId = stagingService.createOrGetForConfirmedTurnAttachment(bobAsset);

        jdbc.update("UPDATE credit_balance SET daily_free_credit = 0, free_credit = 0, paid_credit = 0 WHERE user_id = ?",
                BOB);
        String bobInsufficientReqId = UUID.randomUUID().toString();
        ConversationRunRequest bobInsufficientReq = new ConversationRunRequest(
                bobInsufficientReqId, String.valueOf(BOB_NOTE), "잔액 부족 테스트", null,
                List.of(), List.of(), List.of(bobAttachmentId.toString()), null);
        assertThatThrownBy(() -> admissionTransaction.admit(
                BOB, bobInsufficientReq, BrowserRequestFingerprint.of(bobInsufficientReq)))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .extracting(e -> ((RunAdmissionRejectedException) e).getErrorCode())
                .isEqualTo(ErrorCode.RUN4021);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ai_runs WHERE request_id = ?", Integer.class, bobInsufficientReqId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM turn_attachments WHERE attachment_id = ?", Integer.class, bobAttachmentId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT bound_run_id FROM turn_attachment_staging WHERE attachment_id = ?", UUID.class, bobAttachmentId))
                .isNull();

        jdbc.update("UPDATE credit_balance SET daily_free_credit = 100 WHERE user_id = ?", BOB);
        ConversationRunRequest bobRetryReq = new ConversationRunRequest(
                UUID.randomUUID().toString(), String.valueOf(BOB_NOTE), "잔액 충전 후 재접수", null,
                List.of(), List.of(), List.of(bobAttachmentId.toString()), null);
        RunAdmission bobAdmitted = admissionTransaction.admit(BOB, bobRetryReq, BrowserRequestFingerprint.of(bobRetryReq));
        assertThat(bobAdmitted.runId()).isNotNull();

        // 정상 접수 + 동일 requestId replay
        String reqId = UUID.randomUUID().toString();
        ConversationRunRequest validReq = new ConversationRunRequest(
                reqId, String.valueOf(ALICE_NOTE), "이 두 첨부 풀어줘", null,
                List.of(), List.of(), List.of(pdfAttachmentId.toString(), imgAttachmentId.toString()), null);
        BrowserRequestFingerprint fp = BrowserRequestFingerprint.of(validReq);
        RunAdmission admission = admissionTransaction.admit(ALICE, validReq, fp);
        RunAdmission replayed = admissionTransaction.admit(ALICE, validReq, fp);
        assertThat(replayed.runId()).isEqualTo(admission.runId());

        // 귀속 후 상세 조회에서는 소비된 attachmentId가 더 이상 노출되지 않는다
        assertThat(assetsService.getAssetDetail(ALICE, pdfAsset.getId()).getAttachmentId()).isNull();

        // 귀속된 첨부 자산은 개별 삭제가 차단된다(ASSET4092)
        final long boundImgId = imgAsset.getId();
        assertThatThrownBy(() -> assetsService.deleteAsset(ALICE, boundImgId))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.ASSET4092);

        // RUNNING 전이(started_at 포함) 후 서명 URL 발급 검증
        AiRun run = aiRunRepository.findById(admission.runId()).orElseThrow();
        jdbc.update(
                "UPDATE ai_runs SET status = 'RUNNING', attempt = 1, fence_token = 'fence-1', started_at = now() WHERE run_id = ?",
                run.getId());
        run = aiRunRepository.findById(run.getId()).orElseThrow();

        RunAssetAccess access1 = accessProvider.accessFor(run, null);
        assertThat(access1.turnAttachmentReadUrls())
                .containsOnlyKeys(pdfAttachmentId.toString(), imgAttachmentId.toString());
        InternalRunRequest delivered1 = RunSnapshotRestorer.delivery(run, access1);
        assertThat(delivered1.turnAttachments()).hasSize(2);

        // P1-1: 활성 PDF(ALICE_PDF) 삭제 후 재전달 시 이전 URL 잔존 없음 + fingerprint 불변
        String fpBefore = delivered1.fingerprint().sha256();
        jdbc.update("""
                UPDATE assets
                SET status = 'DELETING', deletion_operation_id = ?, deletion_requested_at = now()
                WHERE id = ?
                """, UUID.randomUUID(), ALICE_PDF);
        RunAssetAccess access2 = accessProvider.accessFor(run, null);
        assertThat(access2.activeNotePdfReadUrls()).doesNotContainKey(String.valueOf(ALICE_PDF));
        InternalRunRequest delivered2 = RunSnapshotRestorer.delivery(run, access2);
        assertThat(delivered2.fingerprint().sha256()).isEqualTo(fpBefore);
        assertThat(delivered2.activeNotePdfs())
                .filteredOn(p -> p.assetId().equals(String.valueOf(ALICE_PDF)))
                .singleElement()
                .satisfies(p -> assertThat(p.readUrl()).isNull());

        // COMPLETED 전이(response_disposition 포함) 후 다른 requestId로 이미 귀속된 UUID 재사용 거부(RUN4221)
        jdbc.update(
                "UPDATE ai_runs SET status = 'COMPLETED', response_disposition = 'substantive', completed_at = now() WHERE run_id = ?",
                run.getId());
        ConversationRunRequest reuseReq = new ConversationRunRequest(
                UUID.randomUUID().toString(), String.valueOf(ALICE_NOTE), "재사용 시도", null,
                List.of(), List.of(), List.of(pdfAttachmentId.toString()), null);
        assertThatThrownBy(() -> admissionTransaction.admit(ALICE, reuseReq, BrowserRequestFingerprint.of(reuseReq)))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .extracting(e -> ((RunAdmissionRejectedException) e).getErrorCode())
                .isEqualTo(ErrorCode.RUN4221);

        // P2-2: run이 삭제되어 bound_run_id가 NULL이 되어도 bound_at이 남아 재사용 불가
        jdbc.update("DELETE FROM ai_runs WHERE run_id = ?", run.getId());
        assertThatThrownBy(() -> admissionTransaction.admit(ALICE, reuseReq, BrowserRequestFingerprint.of(reuseReq)))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .extracting(e -> ((RunAdmissionRejectedException) e).getErrorCode())
                .isEqualTo(ErrorCode.RUN4221);

        // P1-2: 24시간 만료 미귀속 첨부는 cleanup 시 자산/staging 삭제 + outbox 등록, 기귀속 첨부는 보존
        Asset expiredAsset = Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .purpose(AssetPurpose.TURN_ATTACHMENT)
                .fileName("expired.png")
                .fileSize(1024L)
                .mimeType("image/png")
                .objectKey("users/1001/notes/2001/expired.png")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .build();
        expiredAsset.confirmMetadata("c".repeat(64), 1024L, null, 100, 100, 10_000L);
        expiredAsset = assetRepository.saveAndFlush(expiredAsset);
        UUID expiredAttachmentId = stagingService.createOrGetForConfirmedTurnAttachment(expiredAsset);
        jdbc.update("UPDATE turn_attachment_staging SET expires_at = now() - interval '1 minute' WHERE attachment_id = ?",
                expiredAttachmentId);

        assertThat(assetsService.getAssetDetail(ALICE, expiredAsset.getId()).getAttachmentId()).isNull();
        int cleaned = stagingService.cleanupExpiredUnboundAttachments(outboxService);
        assertThat(cleaned).isEqualTo(1);
        assertThat(assetRepository.findById(expiredAsset.getId())).isEmpty();
        assertThat(assetRepository.findById(pdfAsset.getId())).isPresent();
    }
}
