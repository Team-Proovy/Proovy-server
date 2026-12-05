package com.proovy.domain.asset.index;

import static com.proovy.support.db.ProductRows.ALICE;
import static com.proovy.support.db.ProductRows.ALICE_NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.proovy.domain.asset.dto.request.UploadUrlRequest;
import com.proovy.domain.asset.dto.response.AssetDetailResponse;
import com.proovy.domain.asset.dto.response.UploadUrlResponse;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.service.AssetsService;
import com.proovy.domain.note.dto.response.AssetListResponse;
import com.proovy.domain.note.dto.response.NoteDetailResponse;
import com.proovy.domain.note.service.NoteService;
import com.proovy.domain.run.brain.NoteAssetIndexStatus;
import com.proovy.domain.run.snapshot.JdbcRunSnapshotSources;
import com.proovy.domain.run.snapshot.RunSnapshotSources;
import com.proovy.domain.storage.dto.request.BulkDeleteRequest;
import com.proovy.domain.storage.dto.response.AssetSummaryDto;
import com.proovy.domain.storage.dto.response.StorageResponse;
import com.proovy.domain.storage.service.StorageService;
import com.proovy.global.infra.brain.BrainIndexCallException;
import com.proovy.global.infra.brain.BrainIndexClient;
import com.proovy.global.infra.brain.BrainIndexWire;
import com.proovy.global.infra.gcs.GcsService;
import com.proovy.support.db.PostgresTestDatabase;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Task 2.25 실제 PostgreSQL 통합 테스트:
 * <ul>
 *   <li>NOTE_ASSET PDF만 색인 job 생성(TURN_ATTACHMENT·이미지 제외)</li>
 *   <li>페이지 조각(bounded batch) 실행, 스캔 배치 축소, READY / READY_WITH_LIMITATIONS / FAILED 공개 상태 노출</li>
 *   <li>Server 재시작(stale lease takeover) 후 미완료 cursor 재개 및 구 워커 펜스 차단</li>
 *   <li>자산 삭제(단건·일괄·노트 삭제) 시 진행 중 job 취소, Brain 멱등 revoke, 지연 배치 폐기 및 outbox 재시도</li>
 * </ul>
 */
@Tag("postgres")
@ActiveProfiles("test")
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
        "proovy.index.worker-enabled=false",
        "proovy.subscription.plan-transition-fixed-delay-ms=3600000",
        "proovy.subscription.auto-renew-fixed-delay-ms=3600000"
})
class AssetIndexCoordinationPostgresTest {

    private static PostgresTestDatabase db;

    @BeforeAll
    static void setUpDb() {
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
    static void tearDownDb() {
        if (db != null) {
            db.close();
        }
    }

    @Autowired AssetsService assetsService;
    @Autowired NoteService noteService;
    @Autowired StorageService storageService;
    @Autowired AssetIndexJobStore jobStore;
    @Autowired AssetIndexRevokeOutboxStore revokeOutboxStore;
    @Autowired AssetIndexGrantProvider grantProvider;
    @Autowired AssetIndexCoordinationService coordinationService;
    @Autowired AssetIndexProperties indexProperties;
    @Autowired ObjectProvider<BrainIndexClient> brainIndexClientProvider;
    @Autowired JdbcRunSnapshotSources snapshotSources;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean GcsService gcsService;
    @MockitoBean BrainIndexClient brainIndexClient;

    @BeforeEach
    void resetMocksAndTables() {
        reset(gcsService, brainIndexClient);
        jdbc.update("DELETE FROM asset_index_revoke_outbox");
        jdbc.update("DELETE FROM asset_index_jobs");
        jdbc.update("DELETE FROM turn_attachments");
        jdbc.update("DELETE FROM assets");
        when(gcsService.generatePresignedUploadUrl(anyString(), anyString(), anyInt()))
                .thenReturn("https://storage.googleapis.com/proovy-local-assets/upload?sig=1");
        when(gcsService.generatePresignedReadUrl(anyString(), anyInt()))
                .thenAnswer(inv -> "https://storage.googleapis.com/proovy-local-assets/"
                        + inv.getArgument(0) + "?X-Goog-Signature=jobgrant");
    }

    @Test
    void createsDurableIndexJobOnlyForConfirmedNoteAssetPdf() throws Exception {
        byte[] pdfBytes = createPdf(6);
        byte[] pngBytes = createPng();

        // 1. NOTE_ASSET PDF -> job 생성 + confirm 응답 즉시 INDEXING 0/6
        AssetDetailResponse notePdf = confirmAsset(ALICE, ALICE_NOTE, "workbook.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, pdfBytes);
        assertThat(notePdf.getIndexStatus()).isEqualTo("INDEXING");
        assertThat(notePdf.getIndexedPages()).isEqualTo(0);
        assertThat(notePdf.getTotalPages()).isEqualTo(6);
        Integer notePdfJobCount = jdbc.queryForObject(
                "SELECT count(*) FROM asset_index_jobs WHERE asset_id = ?", Integer.class, notePdf.getAssetId());
        assertThat(notePdfJobCount).isEqualTo(1);

        // 2. TURN_ATTACHMENT PDF -> job 미생성, indexStatus/indexedPages null
        AssetDetailResponse turnPdf = confirmAsset(ALICE, ALICE_NOTE, "quiz.pdf", "application/pdf",
                AssetPurpose.TURN_ATTACHMENT, pdfBytes);
        assertThat(turnPdf.getIndexStatus()).isNull();
        assertThat(turnPdf.getIndexedPages()).isNull();
        assertThat(turnPdf.getTotalPages()).isEqualTo(6);
        Integer turnPdfJobCount = jdbc.queryForObject(
                "SELECT count(*) FROM asset_index_jobs WHERE asset_id = ?", Integer.class, turnPdf.getAssetId());
        assertThat(turnPdfJobCount).isZero();

        // 3. NOTE_ASSET Image -> job 미생성, indexStatus/indexedPages null
        AssetDetailResponse noteImg = confirmAsset(ALICE, ALICE_NOTE, "photo.png", "image/png",
                AssetPurpose.NOTE_ASSET, pngBytes);
        assertThat(noteImg.getIndexStatus()).isNull();
        assertThat(noteImg.getIndexedPages()).isNull();
        Integer imgJobCount = jdbc.queryForObject(
                "SELECT count(*) FROM asset_index_jobs WHERE asset_id = ?", Integer.class, noteImg.getAssetId());
        assertThat(imgJobCount).isZero();
    }

    @Test
    void processesBatchesAndReflectsReadyReadyWithLimitationsAndFailedAcrossAllPublicApis() throws Exception {
        // Case A: 25-page PDF -> batch 1 (1..20) INDEXING 20/25 -> batch 2 (21..25) READY 25/25
        AssetDetailResponse pdfA = confirmAsset(ALICE, ALICE_NOTE, "ready.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(25));
        AssetIndexWorker worker = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-A");

        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            boolean done = req.endPage() >= req.totalPages();
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    "SUCCEEDED", done ? "READY" : "INDEXING",
                    req.endPage(), req.endPage(), req.endPage(), 0, 0, 0, List.of());
        }).when(brainIndexClient).indexBatch(any());

        AssetIndexJob claimedA = worker.claimNext().orElseThrow();
        AssetIndexWorker.BatchStepResult step1 = worker.executeSingleBatch(claimedA, 20);
        assertThat(step1.fencedOut()).isFalse();
        assertThat(step1.nextJob()).isNotNull();
        assertThat(step1.nextJob().nextPage()).isEqualTo(21);

        // 중간 진행 상태(20/25) 확인: detail, list, noteDetail, storage, run snapshot
        assertPublicIndexStatus(pdfA.getAssetId(), "INDEXING", 20, 25);
        assertSnapshotIndexStatus(pdfA.getAssetId(), "RUNNING");

        // 두 번째 배치로 READY 완료
        AssetIndexWorker.BatchStepResult step2 = worker.executeSingleBatch(step1.nextJob(), step1.nextBatchSize());
        assertThat(step2.nextJob()).isNull();
        assertPublicIndexStatus(pdfA.getAssetId(), "READY", 25, 25);
        assertSnapshotIndexStatus(pdfA.getAssetId(), "READY");

        // Case B: 10-page PDF -> 일부 스캔 실패 -> READY_WITH_LIMITATIONS (8/10)
        AssetDetailResponse pdfB = confirmAsset(ALICE, ALICE_NOTE, "limited.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(10));
        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    "PARTIAL", "READY_WITH_LIMITATIONS",
                    10, 8, 7, 1, 2, 3, List.of());
        }).when(brainIndexClient).indexBatch(any());
        assertThat(worker.processNextAvailableJob()).isTrue();
        assertPublicIndexStatus(pdfB.getAssetId(), "READY_WITH_LIMITATIONS", 8, 10);
        assertSnapshotIndexStatus(pdfB.getAssetId(), "READY_WITH_LIMITATIONS");

        // Case C: 4-page PDF -> 전체 실패 -> FAILED (0/4)
        AssetDetailResponse pdfC = confirmAsset(ALICE, ALICE_NOTE, "failed.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(4));
        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    "FAILED", "FAILED",
                    4, 0, 0, 0, 4, 4, List.of());
        }).when(brainIndexClient).indexBatch(any());
        assertThat(worker.processNextAvailableJob()).isTrue();
        assertPublicIndexStatus(pdfC.getAssetId(), "FAILED", 0, 4);
        assertSnapshotIndexStatus(pdfC.getAssetId(), "FAILED");
    }

    @Test
    void resumesIncompleteJobAfterServerRestartAndFencesOutStaleWorker() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "restart.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(30));

        AssetIndexWorker workerBeforeRestart = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-old");
        AssetIndexWorker workerAfterRestart = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-new");

        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            boolean done = req.endPage() >= req.totalPages();
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    "SUCCEEDED", done ? "READY" : "INDEXING",
                    req.endPage(), req.endPage(), req.endPage(), 0, 0, 0, List.of());
        }).when(brainIndexClient).indexBatch(any());

        // 1. 구 워커가 claim 후 1..20쪽 완료 뒤 크래시/재시작
        AssetIndexJob oldClaim = workerBeforeRestart.claimNext().orElseThrow();
        AssetIndexWorker.BatchStepResult oldStep1 = workerBeforeRestart.executeSingleBatch(oldClaim, 20);
        assertThat(oldStep1.nextJob()).isNotNull();
        assertThat(oldStep1.nextJob().nextPage()).isEqualTo(21);

        // 2. lease 만료 시뮬레이션 (Server 재시작 후 새 워커가 인수)
        jdbc.update("UPDATE asset_index_jobs SET lease_expires_at = now() - interval '5 seconds' WHERE job_id = ?",
                oldClaim.jobId());

        AssetIndexJob newClaim = workerAfterRestart.claimNext().orElseThrow();
        assertThat(newClaim.jobId()).isEqualTo(oldClaim.jobId());
        assertThat(newClaim.attempt()).isEqualTo(oldClaim.attempt() + 1);
        assertThat(newClaim.fenceToken()).isNotEqualTo(oldClaim.fenceToken());
        assertThat(newClaim.nextPage()).isEqualTo(21);

        // 3. 깨어난 구 워커가 옛 fence로 진행 기록을 쓰려 하면 0 rows(펜스 차단)
        boolean staleWriteAccepted = jobStore.recordBatchProgress(
                oldClaim.jobId(), oldClaim.fenceToken(), oldClaim.leaseOwner(),
                31, 30, 30, 30, 0, 0, AssetIndexJobStatus.READY, indexProperties.leaseTtl());
        assertThat(staleWriteAccepted).isFalse();

        // 4. 새 워커가 21..30쪽 이어서 완료
        workerAfterRestart.processClaimedJob(newClaim);
        AssetIndexJob finalJob = jobStore.findById(oldClaim.jobId()).orElseThrow();
        assertThat(finalJob.status()).isEqualTo(AssetIndexJobStatus.READY);
        assertThat(finalJob.indexedPages()).isEqualTo(30);
        assertPublicIndexStatus(pdf.getAssetId(), "READY", 30, 30);
    }

    @Test
    void deleteRaceCancelsJobDispatchesRevokeAndDiscardsLateInFlightBatch() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "race.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(25));
        AssetIndexWorker worker = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-race");

        when(brainIndexClient.revoke(any())).thenAnswer(inv -> {
            BrainIndexWire.RevokeRequest req = inv.getArgument(0);
            return new BrainIndexWire.RevokeResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.noteId(), req.assetId(), req.jobId(),
                    "asset", "REVOKED", false, 0);
        });

        AssetIndexJob claimed = worker.claimNext().orElseThrow();
        AtomicBoolean deletedMidFlight = new AtomicBoolean(false);

        // Brain 배치 HTTP 호출 도중에 사용자가 자산을 삭제하는 경합 시뮬레이션
        when(brainIndexClient.indexBatch(any())).thenAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            if (deletedMidFlight.compareAndSet(false, true)) {
                assetsService.deleteAsset(ALICE, pdf.getAssetId());
            }
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    "SUCCEEDED", "INDEXING",
                    req.endPage(), req.endPage(), req.endPage(), 0, 0, 0, List.of());
        });

        AssetIndexWorker.BatchStepResult result = worker.executeSingleBatch(claimed, 20);
        assertThat(result.fencedOut()).isTrue();
        assertThat(result.nextJob()).isNull();

        // 삭제 시 Brain revoke가 호출됐고 outbox가 COMPLETED로 정리됨
        ArgumentCaptor<BrainIndexWire.RevokeRequest> revokeCaptor =
                ArgumentCaptor.forClass(BrainIndexWire.RevokeRequest.class);
        verify(brainIndexClient, times(1)).revoke(revokeCaptor.capture());
        assertThat(revokeCaptor.getValue().assetId()).isEqualTo(String.valueOf(pdf.getAssetId()));
        assertThat(revokeCaptor.getValue().noteId()).isEqualTo(String.valueOf(ALICE_NOTE));
        assertThat(revokeCaptor.getValue().jobId()).isNull();
        assertThat(revokeCaptor.getValue().reason()).isEqualTo("asset_deleted");

        String outboxStatus = jdbc.queryForObject(
                "SELECT status FROM asset_index_revoke_outbox WHERE asset_id = ?", String.class, pdf.getAssetId());
        assertThat(outboxStatus).isEqualTo("COMPLETED");

        // 삭제된 자산에는 추가 grant가 발급되지 않는다
        assertThat(grantProvider.issueGrantFor(claimed)).isEmpty();
    }

    @Test
    void revokeOutboxRetriesAfterTransientBrainFailureAndBulkDeleteAlsoRevokes() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "bulk.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));

        // 첫 revoke 호출은 일시적 503 실패 -> outbox PENDING 유지, 두 번째 drain에서 성공
        when(brainIndexClient.revoke(any()))
                .thenThrow(BrainIndexCallException.of(BrainIndexCallException.Kind.UNAVAILABLE, 503, null))
                .thenAnswer(inv -> {
                    BrainIndexWire.RevokeRequest req = inv.getArgument(0);
                    return new BrainIndexWire.RevokeResponse(
                            BrainIndexWire.CONTRACT_VERSION, req.noteId(), req.assetId(), req.jobId(),
                            "asset", "REVOKED", false, 0);
                });

        storageService.bulkDeleteAssets(ALICE, new BulkDeleteRequest(List.of(pdf.getAssetId())));

        String statusAfterFailure = jdbc.queryForObject(
                "SELECT status FROM asset_index_revoke_outbox WHERE asset_id = ?", String.class, pdf.getAssetId());
        assertThat(statusAfterFailure).isEqualTo("PENDING");

        // 백오프 만기 시뮬레이션 후 재전송
        jdbc.update("UPDATE asset_index_revoke_outbox SET next_attempt_at = now() - interval '1 second'");
        int drained = coordinationService.drainDueRevokes(10);
        assertThat(drained).isEqualTo(1);

        String statusAfterRetry = jdbc.queryForObject(
                "SELECT status FROM asset_index_revoke_outbox WHERE asset_id = ?", String.class, pdf.getAssetId());
        assertThat(statusAfterRetry).isEqualTo("COMPLETED");
        verify(brainIndexClient, times(2)).revoke(any());
    }

    @Test
    void brainRevoked409ImmediatelyCancelsJobWithoutRetry() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "revoked409.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(10));
        AssetIndexWorker worker = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-409");

        when(brainIndexClient.indexBatch(any()))
                .thenThrow(BrainIndexCallException.of(BrainIndexCallException.Kind.REVOKED, 409, "asset_revoked"));

        AssetIndexJob claimed = worker.claimNext().orElseThrow();
        worker.processClaimedJob(claimed);

        AssetIndexJob after = jobStore.findById(claimed.jobId()).orElseThrow();
        assertThat(after.status()).isEqualTo(AssetIndexJobStatus.CANCELED);
        assertThat(after.lastErrorCode()).isEqualTo("REVOKED:asset_revoked");
        assertThat(worker.claimNext()).isEmpty();
        assertPublicIndexStatus(pdf.getAssetId(), "NOT_INDEXED", 0, 10);
    }

    private void assertPublicIndexStatus(Long assetId, String expectedStatus, int expectedIndexed, int expectedTotal) {
        AssetDetailResponse detail = assetsService.getAssetDetail(ALICE, assetId);
        assertThat(detail.getIndexStatus()).isEqualTo(expectedStatus);
        assertThat(detail.getIndexedPages()).isEqualTo(expectedIndexed);
        assertThat(detail.getTotalPages()).isEqualTo(expectedTotal);

        AssetListResponse list = noteService.getAssetList(ALICE, ALICE_NOTE, null);
        AssetListResponse.AssetInfo listItem = list.getAssets().stream()
                .filter(a -> a.getAssetId().equals(assetId)).findFirst().orElseThrow();
        assertThat(listItem.getIndexStatus()).isEqualTo(expectedStatus);
        assertThat(listItem.getIndexedPages()).isEqualTo(expectedIndexed);
        assertThat(listItem.getTotalPages()).isEqualTo(expectedTotal);

        NoteDetailResponse noteDetail = noteService.getNoteDetail(ALICE, ALICE_NOTE, 0, 20);
        NoteDetailResponse.AssetInfo noteItem = noteDetail.getAssets().stream()
                .filter(a -> a.getAssetId().equals(assetId)).findFirst().orElseThrow();
        assertThat(noteItem.getIndexStatus()).isEqualTo(expectedStatus);
        assertThat(noteItem.getIndexedPages()).isEqualTo(expectedIndexed);
        assertThat(noteItem.getTotalPages()).isEqualTo(expectedTotal);

        StorageResponse storage = storageService.getStorageUsage(ALICE, null);
        AssetSummaryDto summary = storage.notes().stream()
                .flatMap(n -> n.assets().stream())
                .filter(a -> a.assetId().equals(assetId)).findFirst().orElseThrow();
        assertThat(summary.indexStatus()).isEqualTo(expectedStatus);
        assertThat(summary.indexedPages()).isEqualTo(expectedIndexed);
        assertThat(summary.totalPages()).isEqualTo(expectedTotal);
    }

    private void assertSnapshotIndexStatus(Long assetId, String expectedDbJobStatus) {
        List<RunSnapshotSources.ActiveNotePdfRow> rows = snapshotSources.activeNotePdfs(ALICE_NOTE, 20);
        RunSnapshotSources.ActiveNotePdfRow row = rows.stream()
                .filter(r -> r.assetId() == assetId).findFirst().orElseThrow();
        assertThat(row.indexJobStatus()).isEqualTo(expectedDbJobStatus);
    }

    private AssetDetailResponse confirmAsset(
            long userId, long noteId, String fileName, String mimeType, AssetPurpose purpose, byte[] bytes) {
        UploadUrlRequest req = new UploadUrlRequest(noteId, fileName, mimeType, (long) bytes.length, purpose);
        UploadUrlResponse urlResp = assetsService.generateUploadUrl(userId, req);
        when(gcsService.readFileBytesBoundedPinned(anyString(), anyLong(), any()))
                .thenReturn(new GcsService.PinnedBlobBytes(bytes, 1L));
        return assetsService.confirmUpload(userId, urlResp.getAssetId());
    }

    private static byte[] createPdf(int pages) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int i = 0; i < pages; i++) {
                doc.addPage(new PDPage());
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static byte[] createPng() throws Exception {
        BufferedImage img = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 32, 32);
        g.dispose();
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(img, "png", out);
            return out.toByteArray();
        }
    }
}
