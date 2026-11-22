package com.proovy.domain.run.admission;

import static com.proovy.support.db.ProductRows.ALICE;
import static com.proovy.support.db.ProductRows.ALICE_NOTE;
import static com.proovy.support.db.ProductRows.ALICE_PDF;
import static com.proovy.support.db.ProductRows.ALICE_SECOND_NOTE;
import static com.proovy.support.db.ProductRows.BOB;
import static com.proovy.support.db.ProductRows.BOB_NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.service.TurnAttachmentStagingService;
import com.proovy.domain.run.brain.ExecutionUsage;
import com.proovy.domain.run.brain.InternalRunRequest;
import com.proovy.domain.run.contract.BrowserRequestFingerprint;
import com.proovy.domain.run.contract.ConversationRunRequest;
import com.proovy.domain.run.coordinator.RunAssetAccessProvider;
import com.proovy.domain.run.entity.AiRun;
import com.proovy.domain.run.repository.AiRunRepository;
import com.proovy.domain.run.snapshot.RunAssetAccess;
import com.proovy.domain.run.snapshot.RunSnapshotRestorer;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * 실제 TURN_ATTACHMENT 확정 → 불투명 UUID attachmentId 발급 → run 접수 원자적 귀속 → Brain 요청 서명 URL 발급
 * 및 재전달 시 삭제 자산 URL 제거(P1-1, P1-2) 통합 검증.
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
    @Autowired RunAdmissionTransaction admissionTransaction;
    @Autowired AssetRepository assetRepository;
    @Autowired AiRunRepository aiRunRepository;
    @Autowired RunAssetAccessProvider accessProvider;
    @Autowired JdbcTemplate jdbc;

    @Test
    void confirmedTurnAttachmentsPdfAndImageBindAtomicallyAndRejectCrossScopeAndReuse() {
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

        // NOTE_ASSET(ALICE_PDF)는 turnAttachmentIds로 접수 거부(RUN4221)
        ConversationRunRequest noteAssetAsTurnReq = new ConversationRunRequest(
                UUID.randomUUID().toString(), String.valueOf(ALICE_NOTE), "노트자산 오용", null,
                List.of(), List.of(), List.of(UUID.randomUUID().toString()), null);
        assertThatThrownBy(() -> admissionTransaction.admit(
                ALICE, noteAssetAsTurnReq, BrowserRequestFingerprint.of(noteAssetAsTurnReq)))
                .isInstanceOf(RunAdmissionRejectedException.class);

        // 정상 접수: PDF + 이미지 동시 귀속 및 서명 URL 발급
        ConversationRunRequest validReq = new ConversationRunRequest(
                UUID.randomUUID().toString(), String.valueOf(ALICE_NOTE), "이 두 첨부 풀어줘", null,
                List.of(), List.of(), List.of(pdfAttachmentId.toString(), imgAttachmentId.toString()), null);
        RunAdmission admission = admissionTransaction.admit(ALICE, validReq, BrowserRequestFingerprint.of(validReq));
        AiRun run = aiRunRepository.findById(admission.run().getId()).orElseThrow();
        jdbc.update("UPDATE ai_runs SET status = 'RUNNING', attempt = 1, fence_token = 'fence-1' WHERE run_id = ?",
                run.getId());
        run = aiRunRepository.findById(run.getId()).orElseThrow();

        RunAssetAccess access1 = accessProvider.accessFor(run, null);
        assertThat(access1.turnAttachmentReadUrls())
                .containsOnlyKeys(pdfAttachmentId.toString(), imgAttachmentId.toString());
        InternalRunRequest delivered1 = RunSnapshotRestorer.delivery(run, access1);
        assertThat(delivered1.turnAttachments()).hasSize(2);
        assertThat(delivered1.turnAttachments().get(0).readUrl()).contains("X-Goog-Signature=");
        assertThat(delivered1.turnAttachments().get(1).readUrl()).contains("X-Goog-Signature=");

        // P1-1 검증: 활성 PDF(ALICE_PDF) 삭제 후 같은 attempt 재전달 시 이전 URL이 남지 않고 fingerprint는 동일하다
        String fpBefore = delivered1.fingerprint().sha256();
        assertThat(access1.activeNotePdfReadUrls()).containsKey(String.valueOf(ALICE_PDF));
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

        // run 종료 후 이미 귀속된 attachmentId 재사용 거부(RUN4221)
        jdbc.update(
                "UPDATE ai_runs SET status = 'COMPLETED', completed_at = now() WHERE run_id = ?",
                run.getId());
        ConversationRunRequest reuseReq = new ConversationRunRequest(
                UUID.randomUUID().toString(), String.valueOf(ALICE_NOTE), "재사용 시도", null,
                List.of(), List.of(), List.of(pdfAttachmentId.toString()), null);
        assertThatThrownBy(() -> admissionTransaction.admit(ALICE, reuseReq, BrowserRequestFingerprint.of(reuseReq)))
                .isInstanceOf(RunAdmissionRejectedException.class)
                .extracting(e -> ((RunAdmissionRejectedException) e).getErrorCode())
                .isEqualTo(ErrorCode.RUN4221);
    }
}
