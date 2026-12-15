package com.proovy.domain.asset.index;

import static com.proovy.support.db.ProductRows.ALICE;
import static com.proovy.support.db.ProductRows.ALICE_NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import com.proovy.global.infra.thumbnail.ThumbnailService;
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
        "proovy.asset.cleanup-initial-delay-ms=3600000",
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
    // PDF 커밋 직후의 비동기 썸네일 읽기가 다음 업로드의 GCS stubbing과 경합하지 않게 한다.
    @MockitoBean ThumbnailService thumbnailService;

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
        verify(thumbnailService).enqueuePdfThumbnailJobInCurrentTx(notePdf.getAssetId());
        verify(thumbnailService).enqueuePdfThumbnailJobInCurrentTx(turnPdf.getAssetId());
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

        // Case B: 10-page scan PDF -> 5쪽씩 2배치(1..5, 6..10, 스캔이라 가속 안 함) -> 일부 실패 -> READY_WITH_LIMITATIONS (8/10)
        AssetDetailResponse pdfB = confirmAsset(ALICE, ALICE_NOTE, "limited.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(10));
        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            boolean done = req.endPage() >= req.totalPages();
            int processed = req.endPage();
            int failed = done ? 2 : 0;
            int limited = done ? 1 : 0;
            int succeeded = processed - failed - limited;
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    done ? "PARTIAL" : "SUCCEEDED", done ? "READY_WITH_LIMITATIONS" : "INDEXING",
                    processed, succeeded + limited, succeeded, limited, failed, 3, List.of());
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

        // 비동기 post-commit revoke가 COMPLETED로 완료될 때까지 짧게 대기
        String outboxStatus = awaitRevokeOutboxStatus(pdf.getAssetId(), "COMPLETED");
        assertThat(outboxStatus).isEqualTo("COMPLETED");

        ArgumentCaptor<BrainIndexWire.RevokeRequest> revokeCaptor =
                ArgumentCaptor.forClass(BrainIndexWire.RevokeRequest.class);
        verify(brainIndexClient, times(1)).revoke(revokeCaptor.capture());
        assertThat(revokeCaptor.getValue().assetId()).isEqualTo(String.valueOf(pdf.getAssetId()));
        assertThat(revokeCaptor.getValue().noteId()).isEqualTo(String.valueOf(ALICE_NOTE));
        assertThat(revokeCaptor.getValue().jobId()).isNull();
        assertThat(revokeCaptor.getValue().reason()).isEqualTo("asset_deleted");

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
        awaitRevokeAttemptCount(pdf.getAssetId(), 1);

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

    @Test
    void revokeRecoveryRunsWhenWorkerDisabledWithoutClaimingBatchJobs() throws Exception {
        AssetDetailResponse pdfKeep = confirmAsset(ALICE, ALICE_NOTE, "keep.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));
        AssetDetailResponse pdfDel = confirmAsset(ALICE, ALICE_NOTE, "del.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));

        // 첫 inline revoke 실패로 PENDING outbox 적재 후, workerEnabled=false 워커 기동 시 자동 복구 확인
        when(brainIndexClient.revoke(any()))
                .thenThrow(BrainIndexCallException.of(BrainIndexCallException.Kind.UNAVAILABLE, 503, null))
                .thenAnswer(inv -> {
                    BrainIndexWire.RevokeRequest req = inv.getArgument(0);
                    return new BrainIndexWire.RevokeResponse(
                            BrainIndexWire.CONTRACT_VERSION, req.noteId(), req.assetId(), req.jobId(),
                            "asset", "REVOKED", false, 0);
                });
        assetsService.deleteAsset(ALICE, pdfDel.getAssetId());
        awaitRevokeAttemptCount(pdfDel.getAssetId(), 1);
        jdbc.update("UPDATE asset_index_revoke_outbox SET next_attempt_at = now() - interval '1 second'");

        AssetIndexProperties disabledBatchProps = new AssetIndexProperties(
                "pdf-index-v1", false, 1, 20, 5,
                java.time.Duration.ofSeconds(30), java.time.Duration.ofSeconds(60),
                java.time.Duration.ofMillis(100), 5, 3, java.time.Duration.ofSeconds(1),
                10, java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(10),
                java.time.Duration.ofSeconds(45), java.time.Duration.ofMillis(100), true);
        AssetIndexWorker worker = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, disabledBatchProps, "worker-revoke-only");
        worker.start();
        try {
            assertThat(worker.isRevokeRecoveryActive()).isTrue();
            assertThat(worker.isBatchPollingActive()).isFalse();

            String status = "PENDING";
            for (int i = 0; i < 30; i++) {
                status = jdbc.queryForObject(
                        "SELECT status FROM asset_index_revoke_outbox WHERE asset_id = ?", String.class, pdfDel.getAssetId());
                if ("COMPLETED".equals(status)) {
                    break;
                }
                Thread.sleep(100);
            }
            assertThat(status).isEqualTo("COMPLETED");
            // 배치 폴링은 비활성이므로 pdfKeep job은 여전히 PENDING이어야 한다
            String keepStatus = jdbc.queryForObject(
                    "SELECT status FROM asset_index_jobs WHERE asset_id = ?", String.class, pdfKeep.getAssetId());
            assertThat(keepStatus).isEqualTo("PENDING");
        } finally {
            worker.stop();
        }
    }

    @Test
    void transientBrainOutageNeverStrandsRevokeAndClaimPreventsDuplicateBurnAndPermanentFailureIsReplayable() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "outage.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));

        when(brainIndexClient.revoke(any()))
                .thenThrow(BrainIndexCallException.of(BrainIndexCallException.Kind.UNAVAILABLE, 503, null));
        assetsService.deleteAsset(ALICE, pdf.getAssetId());
        awaitRevokeAttemptCount(pdf.getAssetId(), 1);

        // 12회 연속 일시 장애(> revokeMaxAttempts=10)에도 FAILED로 고착되지 않고 PENDING 유지
        for (int i = 0; i < 11; i++) {
            jdbc.update("UPDATE asset_index_revoke_outbox SET next_attempt_at = now() - interval '1 second'");
            assertThat(coordinationService.drainDueRevokes(10)).isZero();
        }
        String statusAfter12 = jdbc.queryForObject(
                "SELECT status FROM asset_index_revoke_outbox WHERE asset_id = ?", String.class, pdf.getAssetId());
        Integer attemptsAfter12 = jdbc.queryForObject(
                "SELECT attempt_count FROM asset_index_revoke_outbox WHERE asset_id = ?", Integer.class, pdf.getAssetId());
        assertThat(statusAfter12).isEqualTo("PENDING");
        assertThat(attemptsAfter12).isEqualTo(12);

        // 동시 claim 방지 검증: owner-1이 선점 중이면 owner-2는 빈 목록을 받는다
        jdbc.update("UPDATE asset_index_revoke_outbox SET next_attempt_at = now() - interval '1 second'");
        var claimedBy1 = revokeOutboxStore.claimDuePending("owner-1", java.time.Duration.ofSeconds(30), 10);
        assertThat(claimedBy1).hasSize(1);
        var claimedBy2 = revokeOutboxStore.claimDuePending("owner-2", java.time.Duration.ofSeconds(30), 10);
        assertThat(claimedBy2).isEmpty();
        // lease 해제 후 Brain 복구 시 COMPLETED
        jdbc.update("UPDATE asset_index_revoke_outbox SET lease_owner = NULL, lease_expires_at = NULL, next_attempt_at = now() - interval '1 second'");
        doAnswer(inv -> {
            BrainIndexWire.RevokeRequest req = inv.getArgument(0);
            return new BrainIndexWire.RevokeResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.noteId(), req.assetId(), req.jobId(),
                    "asset", "REVOKED", false, 0);
        }).when(brainIndexClient).revoke(any());
        assertThat(coordinationService.drainDueRevokes(10)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT status FROM asset_index_revoke_outbox WHERE asset_id = ?", String.class, pdf.getAssetId()))
                .isEqualTo("COMPLETED");

        // 영구 오류(400 INVALID_REQUEST)는 FAILED로 가시화되고 requeueFailedRevokes()로 재처리 가능
        long permId = revokeOutboxStore.enqueueInCurrentTx(ALICE_NOTE, 99999L, null, "asset_deleted");
        doAnswer(inv -> {
            throw BrainIndexCallException.of(BrainIndexCallException.Kind.INVALID_REQUEST, 400, null);
        }).when(brainIndexClient).revoke(any());
        for (int i = 0; i < indexProperties.revokeMaxAttempts(); i++) {
            jdbc.update("UPDATE asset_index_revoke_outbox SET next_attempt_at = now() - interval '1 second' WHERE id = ?", permId);
            coordinationService.drainDueRevokes(10);
        }
        assertThat(jdbc.queryForObject("SELECT status FROM asset_index_revoke_outbox WHERE id = ?", String.class, permId))
                .isEqualTo("FAILED");
        assertThat(coordinationService.requeueFailedRevokes()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM asset_index_revoke_outbox WHERE id = ?", String.class, permId))
                .isEqualTo("PENDING");
    }

    @Test
    void grantSigningFailureRoutesThroughBoundedRetryToTerminalFailed() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "signer-fail.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));
        jdbc.update("UPDATE asset_index_jobs SET max_batch_retries = 2 WHERE asset_id = ?", pdf.getAssetId());
        when(gcsService.generatePresignedReadUrl(anyString(), anyInt()))
                .thenThrow(new RuntimeException("gcs-signer-unavailable"));

        AssetIndexWorker worker = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-grant");

        for (int i = 0; i < 3; i++) {
            jdbc.update("UPDATE asset_index_jobs SET next_attempt_at = now() - interval '1 second' WHERE asset_id = ?", pdf.getAssetId());
            assertThat(worker.processNextAvailableJob()).isTrue();
        }
        UUID jobId = jdbc.queryForObject(
                "SELECT job_id FROM asset_index_jobs WHERE asset_id = ?", UUID.class, pdf.getAssetId());
        AssetIndexJob finalJob = jobStore.findById(jobId).orElseThrow();
        assertThat(finalJob.status()).isEqualTo(AssetIndexJobStatus.FAILED);
        assertThat(finalJob.lastErrorCode()).isEqualTo("GRANT_ISSUANCE_FAILED");
        assertThat(finalJob.leaseOwner()).isNull();
        assertPublicIndexStatus(pdf.getAssetId(), "FAILED", 0, 5);
    }

    @Test
    void activeBatchRenewsLeaseViaHeartbeatDuringLongRunningBrainCall() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "slow-scan.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));
        AssetIndexProperties shortLeaseProps = new AssetIndexProperties(
                "pdf-index-v1", false, 1, 20, 5,
                java.time.Duration.ofMillis(1500), java.time.Duration.ofSeconds(30),
                java.time.Duration.ofSeconds(5), 5, 3, java.time.Duration.ofSeconds(1),
                10, java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(30),
                java.time.Duration.ofSeconds(30), java.time.Duration.ofSeconds(5), true);
        AssetIndexWorker worker = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, shortLeaseProps, "worker-hb");

        AssetIndexJob claimed = worker.claimNext().orElseThrow();
        java.time.Instant initialExpiry = claimed.leaseExpiresAt();

        java.util.concurrent.atomic.AtomicReference<java.time.Instant> observedMidFlightExpiry =
                new java.util.concurrent.atomic.AtomicReference<>();
        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            Thread.sleep(1100);
            observedMidFlightExpiry.set(jobStore.findById(claimed.jobId()).orElseThrow().leaseExpiresAt());
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    "SUCCEEDED", "READY", 5, 5, 5, 0, 0, 5, List.of());
        }).when(brainIndexClient).indexBatch(any());

        AssetIndexWorker.BatchStepResult step = worker.executeSingleBatch(claimed, 5);
        assertThat(step.fencedOut()).isFalse();
        assertThat(observedMidFlightExpiry.get()).isAfter(initialExpiry);
        assertPublicIndexStatus(pdf.getAssetId(), "READY", 5, 5);
    }

    @Test
    void brainStaleLease409MapsToFencedOutWithoutMarkingNewOwnersJobTerminal() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "stale-fence.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(10));
        AssetIndexWorker workerOld = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-old");
        AssetIndexWorker workerNew = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-new");

        AssetIndexJob oldClaim = workerOld.claimNext().orElseThrow();
        assertThat(oldClaim.attempt()).isEqualTo(1);
        assertThat(oldClaim.fenceToken()).isNotBlank();

        // 구 워커의 배치 요청에 attempt=1, fence_token이 실리고 Brain이 409 STALE_LEASE를 반환하는 시나리오
        java.util.concurrent.atomic.AtomicReference<BrainIndexWire.BatchRequest> captured =
                new java.util.concurrent.atomic.AtomicReference<>();
        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            captured.set(req);
            // 호출 직전 새 워커가 takeover 했다고 가정
            jdbc.update("UPDATE asset_index_jobs SET lease_expires_at = now() - interval '1 second' WHERE job_id = ?",
                    oldClaim.jobId());
            workerNew.claimNext().orElseThrow();
            throw BrainIndexCallException.of(BrainIndexCallException.Kind.STALE_LEASE, 409, "stale_attempt");
        }).when(brainIndexClient).indexBatch(any());

        AssetIndexWorker.BatchStepResult result = workerOld.executeSingleBatch(oldClaim, 10);
        assertThat(result.fencedOut()).isTrue();
        assertThat(result.nextJob()).isNull();
        assertThat(captured.get().attempt()).isEqualTo(1);
        assertThat(captured.get().fenceToken()).isEqualTo(oldClaim.fenceToken());

        // 새 워커가 소유한 job은 FAILED/CANCELED가 아니라 그대로 RUNNING(attempt=2, worker-new) 유지되어야 한다
        AssetIndexJob current = jobStore.findById(oldClaim.jobId()).orElseThrow();
        assertThat(current.status()).isEqualTo(AssetIndexJobStatus.RUNNING);
        assertThat(current.attempt()).isEqualTo(2);
        assertThat(current.leaseOwner()).isEqualTo("worker-new");
    }

    @Test
    void sameProcessReclaimUsesUniqueOutboxFenceAndBlocksStalePermanentError() {
        long outboxId = revokeOutboxStore.enqueueInCurrentTx(ALICE_NOTE, 77777L, null, "asset_deleted");

        // 1차 선점 후 lease 만료 -> 같은 프로세스가 새 고유 토큰으로 2차 선점
        String token1 = AssetIndexCoordinationService.newClaimToken();
        var claim1 = revokeOutboxStore.claimDuePending(token1, java.time.Duration.ofSeconds(30), 3);
        assertThat(claim1).hasSize(1);

        jdbc.update("UPDATE asset_index_revoke_outbox SET lease_expires_at = now() - interval '1 second' WHERE id = ?", outboxId);
        String token2 = AssetIndexCoordinationService.newClaimToken();
        assertThat(token2).isNotEqualTo(token1);
        var claim2 = revokeOutboxStore.claimDuePending(token2, java.time.Duration.ofSeconds(30), 3);
        assertThat(claim2).hasSize(1);

        // 만료된 1차 시도의 영구 오류 반영은 0 rows(차단)되어야 하며, 2차 시도의 정상 완료가 성공해야 한다
        boolean staleErrorApplied = revokeOutboxStore.recordPermanentFailure(
                outboxId, token1, "INVALID_REQUEST", java.time.Duration.ofSeconds(5), 1);
        assertThat(staleErrorApplied).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM asset_index_revoke_outbox WHERE id = ?", String.class, outboxId))
                .isEqualTo("PENDING");

        assertThat(revokeOutboxStore.markCompleted(outboxId, token2)).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM asset_index_revoke_outbox WHERE id = ?", String.class, outboxId))
                .isEqualTo("COMPLETED");
    }

    @Test
    void maintenanceFallbackResumesRetriesAndCompletesAtZeroServiceWorkersWithoutBackgroundPoller() throws Exception {
        // 1. 서비스 워커가 0개인 zero-scale 구간 시뮬레이션: workerEnabled=false, revokeRecoveryEnabled=false
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "zero-scale-fallback.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(12));
        UUID jobId = jdbc.queryForObject(
                "SELECT job_id FROM asset_index_jobs WHERE asset_id = ?", UUID.class, pdf.getAssetId());

        AssetIndexProperties maintenanceOnlyProps = new AssetIndexProperties(
                "pdf-index-v1", false, 1, 20, 5,
                java.time.Duration.ofSeconds(90), java.time.Duration.ofSeconds(180),
                java.time.Duration.ofSeconds(2), 5, 3, java.time.Duration.ofSeconds(1),
                10, java.time.Duration.ofSeconds(5), java.time.Duration.ofMinutes(5),
                java.time.Duration.ofSeconds(45), java.time.Duration.ofSeconds(5),
                false);
        AssetIndexWorker maintenanceWorker = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider,
                maintenanceOnlyProps, "maintenance-job-worker");
        maintenanceWorker.start();
        try {
            // P2 검증: 유지보수 프로파일 설정에서는 백그라운드 배치/revoke 폴러가 절대 기동되지 않는다.
            assertThat(maintenanceWorker.isRunning()).isFalse();
            assertThat(maintenanceWorker.isBatchPollingActive()).isFalse();
            assertThat(maintenanceWorker.isRevokeRecoveryActive()).isFalse();

            // 2. 유지보수 1차 실행(maxBatches=1): 첫 배치(1..5)만 처리하고 펜스 유지 하에 lease를 반납(PENDING)
            List<BrainIndexWire.BatchRequest> recordedCalls = new java.util.ArrayList<>();
            doAnswer(inv -> {
                BrainIndexWire.BatchRequest req = inv.getArgument(0);
                recordedCalls.add(req);
                int processed = req.endPage();
                String status = processed >= req.totalPages() ? "READY" : "INDEXING";
                return new BrainIndexWire.BatchResponse(
                        BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                        req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                        "SUCCEEDED", status, processed, processed, processed, 0, 0,
                        req.endPage() - req.startPage() + 1, List.of());
            }).when(brainIndexClient).indexBatch(any(), any());

            AssetIndexWorker.BoundedIndexDrainResult pass1 =
                    maintenanceWorker.drainDueIndexBatchesBounded(1, 30_000L, System::nanoTime);
            assertThat(pass1.batchesProcessed()).isEqualTo(1);
            assertThat(pass1.jobsClaimed()).isEqualTo(1);
            assertThat(pass1.deferred()).isTrue();
            assertThat(recordedCalls).hasSize(1);
            assertThat(recordedCalls.get(0).startPage()).isEqualTo(1);
            assertThat(recordedCalls.get(0).endPage()).isEqualTo(5);
            String firstFence = recordedCalls.get(0).fenceToken();

            AssetIndexJob afterPass1 = jobStore.findById(jobId).orElseThrow();
            assertThat(afterPass1.status()).isEqualTo(AssetIndexJobStatus.PENDING);
            assertThat(afterPass1.nextPage()).isEqualTo(6);
            assertThat(afterPass1.leaseOwner()).isNull();
            assertThat(afterPass1.leaseExpiresAt()).isNull();
            // 구 펜스로 임의 기록 시도는 거부된다
            assertThat(jobStore.recordBatchProgress(
                    jobId, "stale-fence", "maintenance-job-worker", 12, 12, 12, 12, 0, 0,
                    AssetIndexJobStatus.READY, java.time.Duration.ofSeconds(90))).isFalse();

            // 3. 유지보수 2차 실행: Brain 일시 장애(503) -> 백오프 재시도 예약(PENDING, batch_retry_count=1)
            org.mockito.Mockito.doThrow(BrainIndexCallException.of(BrainIndexCallException.Kind.UNAVAILABLE, 503, null))
                    .when(brainIndexClient).indexBatch(any(), any());
            AssetIndexWorker.BoundedIndexDrainResult pass2 =
                    maintenanceWorker.drainDueIndexBatchesBounded(2, 30_000L, System::nanoTime);
            assertThat(pass2.batchesProcessed()).isEqualTo(1);
            AssetIndexJob afterPass2 = jobStore.findById(jobId).orElseThrow();
            assertThat(afterPass2.status()).isEqualTo(AssetIndexJobStatus.PENDING);
            assertThat(afterPass2.batchRetryCount()).isEqualTo(1);
            assertThat(afterPass2.nextPage()).isEqualTo(6);

            // 4. 백오프 만기 후 유지보수 3차 실행: 새 attempt/fence로 6..12를 이어서 완료(READY)
            jdbc.update("UPDATE asset_index_jobs SET next_attempt_at = now() - interval '1 second' WHERE job_id = ?", jobId);
            doAnswer(inv -> {
                BrainIndexWire.BatchRequest req = inv.getArgument(0);
                recordedCalls.add(req);
                int processed = req.endPage();
                String status = processed >= req.totalPages() ? "READY" : "INDEXING";
                return new BrainIndexWire.BatchResponse(
                        BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                        req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                        "SUCCEEDED", status, processed, processed, processed, 0, 0,
                        req.endPage() - req.startPage() + 1, List.of());
            }).when(brainIndexClient).indexBatch(any(), any());

            AssetIndexWorker.BoundedIndexDrainResult pass3 =
                    maintenanceWorker.drainDueIndexBatchesBounded(4, 30_000L, System::nanoTime);
            assertThat(pass3.batchesProcessed()).isEqualTo(2);
            assertThat(pass3.deferred()).isFalse();
            assertThat(recordedCalls.get(1).startPage()).isEqualTo(6);
            assertThat(recordedCalls.get(1).attempt()).isEqualTo(3);
            assertThat(recordedCalls.get(1).fenceToken()).isNotEqualTo(firstFence);
            assertPublicIndexStatus(pdf.getAssetId(), "READY", 12, 12);

            // 5. 명시적 유한 revoke 드레인 검증(batchLimit=1 -> deferred=true, 2차 실행 -> 완료)
            revokeOutboxStore.enqueueInCurrentTx(ALICE_NOTE, 91001L, null, "asset_deleted");
            revokeOutboxStore.enqueueInCurrentTx(ALICE_NOTE, 91002L, null, "asset_deleted");
            doAnswer(inv -> {
                BrainIndexWire.RevokeRequest req = inv.getArgument(0);
                return new BrainIndexWire.RevokeResponse(
                        BrainIndexWire.CONTRACT_VERSION, req.noteId(), req.assetId(), req.jobId(),
                        "asset", "REVOKED", false, 1);
            }).when(brainIndexClient).revoke(any(), any());

            AssetIndexCoordinationService.BoundedRevokeDrainResult rev1 =
                    coordinationService.drainDueRevokesBounded(1, 15_000L, System::nanoTime);
            assertThat(rev1.completed()).isEqualTo(1);
            assertThat(rev1.deferred()).isTrue();

            AssetIndexCoordinationService.BoundedRevokeDrainResult rev2 =
                    coordinationService.drainDueRevokesBounded(5, 15_000L, System::nanoTime);
            assertThat(rev2.completed()).isEqualTo(1);
            assertThat(rev2.deferred()).isFalse();
        } finally {
            maintenanceWorker.stop();
        }
    }

    @Test
    void slowHealthyBatchDefersWithoutConsumingRetryBudgetAndCompletesWithinAgreedBudget() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "slow-healthy-batch.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(10));
        UUID jobId = jdbc.queryForObject(
                "SELECT job_id FROM asset_index_jobs WHERE asset_id = ?", UUID.class, pdf.getAssetId());

        // Real loopback delayed Brain HTTP server: each batch takes ~300ms (simulating a healthy slow 90s-120s scan batch).
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.sun.net.httpserver.HttpServer delayedBrain =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicInteger httpCalls = new java.util.concurrent.atomic.AtomicInteger();
        delayedBrain.createContext("/internal/v1/index/batches", exchange -> {
            try {
                byte[] reqBytes = exchange.getRequestBody().readAllBytes();
                var node = mapper.readTree(reqBytes);
                httpCalls.incrementAndGet();
                Thread.sleep(400);
                int startPage = node.get("start_page").asInt();
                int endPage = node.get("end_page").asInt();
                int totalPages = node.get("total_pages").asInt();
                String indexStatus = endPage >= totalPages ? "READY" : "INDEXING";
                String respJson = """
                        {
                          "contract_version": "internal-index-v1",
                          "job_id": "%s",
                          "note_id": "%s",
                          "asset_id": "%s",
                          "sha256": "%s",
                          "extraction_version": "%s",
                          "start_page": %d,
                          "end_page": %d,
                          "total_pages": %d,
                          "batch_status": "SUCCEEDED",
                          "index_status": "%s",
                          "processed_pages": %d,
                          "indexed_pages": %d,
                          "succeeded_pages": %d,
                          "limited_pages": 0,
                          "failed_pages": 0,
                          "vlm_calls": %d,
                          "pages": []
                        }
                        """.formatted(
                        node.get("job_id").asText(),
                        node.get("note_id").asText(),
                        node.get("asset_id").asText(),
                        node.get("sha256").asText(),
                        node.get("extraction_version").asText(),
                        startPage, endPage, totalPages, indexStatus,
                        endPage, endPage, endPage, (endPage - startPage + 1));
                byte[] out = respJson.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, out.length);
                exchange.getResponseBody().write(out);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        delayedBrain.start();

        try {
            var brainProps = new com.proovy.global.infra.brain.BrainClientProperties(
                    java.net.URI.create("http://127.0.0.1:" + delayedBrain.getAddress().getPort()),
                    new com.proovy.global.infra.brain.BrainClientProperties.Auth(
                            com.proovy.global.infra.brain.BrainClientProperties.AuthMode.SHARED_TOKEN, null, "test-token"),
                    java.time.Duration.ofSeconds(2),
                    java.time.Duration.ofSeconds(5),
                    java.time.Duration.ofSeconds(15),
                    java.time.Duration.ofSeconds(15),
                    java.time.Duration.ofSeconds(15),
                    java.time.Duration.ofSeconds(30),
                    org.springframework.util.unit.DataSize.ofMegabytes(2));
            com.proovy.global.infra.brain.BrainIndexClient realClient =
                    new com.proovy.global.infra.brain.HttpBrainIndexClient(
                            brainProps,
                            new com.proovy.global.infra.brain.SharedTokenCredentials("test-token"),
                            java.time.Duration.ofSeconds(180));
            org.springframework.beans.factory.ObjectProvider<com.proovy.global.infra.brain.BrainIndexClient> realProvider =
                    new org.springframework.beans.factory.ObjectProvider<>() {
                        @Override
                        public com.proovy.global.infra.brain.BrainIndexClient getIfAvailable() {
                            return realClient;
                        }

                        @Override
                        public com.proovy.global.infra.brain.BrainIndexClient getObject() {
                            return realClient;
                        }

                        @Override
                        public com.proovy.global.infra.brain.BrainIndexClient getObject(Object... args) {
                            return realClient;
                        }

                        @Override
                        public com.proovy.global.infra.brain.BrainIndexClient getIfUnique() {
                            return realClient;
                        }
                    };
            AssetIndexProperties maintProps = new AssetIndexProperties(
                    "pdf-index-v1", false, 1, 20, 5,
                    java.time.Duration.ofSeconds(90), java.time.Duration.ofSeconds(180),
                    java.time.Duration.ofSeconds(2), 5, 3, java.time.Duration.ofSeconds(1),
                    10, java.time.Duration.ofSeconds(5), java.time.Duration.ofMinutes(5),
                    java.time.Duration.ofSeconds(45), java.time.Duration.ofSeconds(5),
                    false);
            AssetIndexWorker worker = new AssetIndexWorker(
                    jobStore, grantProvider, coordinationService, realProvider, maintProps, "maint-slow-batch");

            // 1. Repeated short passes (< minBatchStartBudgetMs=450ms) defer BEFORE claiming and never burn retry budget.
            for (int i = 0; i < 5; i++) {
                var shortRes = worker.drainDueIndexBatchesBounded(4, 250L, 450L, 80L, System::nanoTime);
                assertThat(shortRes.batchesProcessed()).isZero();
                assertThat(shortRes.jobsClaimed()).isZero();
                assertThat(shortRes.deferred()).isTrue();
            }
            assertThat(httpCalls.get()).isZero();
            AssetIndexJob afterShortPasses = jobStore.findById(jobId).orElseThrow();
            assertThat(afterShortPasses.status()).isEqualTo(AssetIndexJobStatus.PENDING);
            assertThat(afterShortPasses.batchRetryCount()).isZero();

            // 2. Tight pass that admits a batch but hits local maintenance budget timeout (~150ms < 400ms)
            //    releases lease back to PENDING (with 1000ms commit reserve) without consuming fault retry budget.
            var tightRes = worker.drainDueIndexBatchesBounded(4, 1_150L, 100L, 1_000L, System::nanoTime);
            assertThat(tightRes.batchesProcessed()).isZero();
            assertThat(tightRes.deferred()).isTrue();
            AssetIndexJob afterTightPass = jobStore.findById(jobId).orElseThrow();
            assertThat(afterTightPass.status()).isEqualTo(AssetIndexJobStatus.PENDING);
            assertThat(afterTightPass.batchRetryCount()).isZero();
            assertThat(afterTightPass.leaseOwner()).isNull();

            // 3. After the deferral delay elapses (next scheduled maintenance pass), pass with agreed budget
            //    (2200ms total, 1900ms min start, 300ms commit reserve):
            //    admits batch 1 (1..5, ~400ms), commits next_page=6, then defers batch 2 cleanly (remaining < 1900ms).
            jdbc.update("UPDATE asset_index_jobs SET next_attempt_at = now() - interval '1 second' WHERE job_id = ?", jobId);
            var pass1 = worker.drainDueIndexBatchesBounded(4, 2_200L, 1_900L, 300L, System::nanoTime);
            assertThat(pass1.batchesProcessed()).isEqualTo(1);
            assertThat(pass1.deferred()).isTrue();
            AssetIndexJob afterPass1 = jobStore.findById(jobId).orElseThrow();
            assertThat(afterPass1.status()).isEqualTo(AssetIndexJobStatus.PENDING);
            assertThat(afterPass1.nextPage()).isEqualTo(6);
            assertThat(afterPass1.batchRetryCount()).isZero();
            assertThat(afterPass1.leaseOwner()).isNull();

            // 4. Next maintenance pass resumes from next_page=6 and completes to READY with 0 fault retries.
            var pass2 = worker.drainDueIndexBatchesBounded(4, 2_500L, 1_900L, 300L, System::nanoTime);
            assertThat(pass2.batchesProcessed()).isEqualTo(1);
            assertThat(pass2.deferred()).isFalse();
            AssetIndexJob completed = jobStore.findById(jobId).orElseThrow();
            assertThat(completed.status()).isEqualTo(AssetIndexJobStatus.READY);
            assertThat(completed.batchRetryCount()).isZero();
            assertPublicIndexStatus(pdf.getAssetId(), "READY", 10, 10);
        } finally {
            delayedBrain.stop(0);
        }
    }

    @Test
    void blockedDbMutationRespectsRemainingStageDeadlineForIndexAndRevoke() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "blocked-db.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));
        AssetIndexJob claimedJob = jobStore.claimNext("owner-x", "fence-x", java.time.Duration.ofSeconds(90))
                .orElseThrow();
        UUID jobId = claimedJob.jobId();
        long outboxId = revokeOutboxStore.enqueueInCurrentTx(ALICE_NOTE, 99123L, null, "asset_deleted");
        var claimedRevokes = revokeOutboxStore.claimPendingByIds(
                List.of(outboxId), "owner-x", java.time.Duration.ofSeconds(45));
        assertThat(claimedRevokes).hasSize(1);

        var lockExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            // 1. Hold FOR UPDATE lock on asset_index_jobs row for 1,200ms; bounded progress update with 180ms deadline must fail fast.
            java.util.concurrent.CountDownLatch jobLockHeld = new java.util.concurrent.CountDownLatch(1);
            var jobBlocker = lockExecutor.submit(() -> {
                try (java.sql.Connection conn = java.sql.DriverManager.getConnection(
                        db.jdbcUrl(), PostgresTestDatabase.adminUser(), PostgresTestDatabase.adminPassword())) {
                    conn.setAutoCommit(false);
                    try (java.sql.PreparedStatement ps = conn.prepareStatement(
                            "SELECT job_id FROM asset_index_jobs WHERE job_id = ? FOR UPDATE")) {
                        ps.setObject(1, jobId);
                        ps.executeQuery().next();
                    }
                    jobLockHeld.countDown();
                    Thread.sleep(1_200);
                    conn.rollback();
                } catch (Exception ignored) {
                }
            });
            assertThat(jobLockHeld.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            long jobDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(180L);
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> jobStore.recordBatchProgress(
                    jobId, "fence-x", "owner-x", 6, 5, 5, 5, 0, 0,
                    AssetIndexJobStatus.READY, java.time.Duration.ofSeconds(90), jobDeadline, System::nanoTime))
                    .satisfies(ex -> assertThat(
                            com.proovy.global.maintenance.DbDeadlineSupport.isPostgresTimeout(ex)
                                    || ex instanceof com.proovy.global.maintenance.DbDeadlineSupport.DeadlineExceededException)
                            .isTrue());
            long jobElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(jobElapsedMs).isLessThan(900L);
            jobBlocker.get(5, java.util.concurrent.TimeUnit.SECONDS);

            // 2. Hold FOR UPDATE lock on asset_index_revoke_outbox row for 1,200ms; bounded markCompleted with 180ms deadline must fail fast.
            java.util.concurrent.CountDownLatch revokeLockHeld = new java.util.concurrent.CountDownLatch(1);
            var revokeBlocker = lockExecutor.submit(() -> {
                try (java.sql.Connection conn = java.sql.DriverManager.getConnection(
                        db.jdbcUrl(), PostgresTestDatabase.adminUser(), PostgresTestDatabase.adminPassword())) {
                    conn.setAutoCommit(false);
                    try (java.sql.PreparedStatement ps = conn.prepareStatement(
                            "SELECT id FROM asset_index_revoke_outbox WHERE id = ? FOR UPDATE")) {
                        ps.setLong(1, outboxId);
                        ps.executeQuery().next();
                    }
                    revokeLockHeld.countDown();
                    Thread.sleep(1_200);
                    conn.rollback();
                } catch (Exception ignored) {
                }
            });
            assertThat(revokeLockHeld.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            long revokeDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(180L);
            long t1 = System.nanoTime();
            assertThatThrownBy(() -> revokeOutboxStore.markCompleted(outboxId, "owner-x", revokeDeadline, System::nanoTime))
                    .satisfies(ex -> assertThat(
                            com.proovy.global.maintenance.DbDeadlineSupport.isPostgresTimeout(ex)
                                    || ex instanceof com.proovy.global.maintenance.DbDeadlineSupport.DeadlineExceededException)
                            .isTrue());
            long revokeElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);
            assertThat(revokeElapsedMs).isLessThan(900L);
            revokeBlocker.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            lockExecutor.shutdownNow();
        }
    }

    @Test
    void oldestAlwaysBudgetExceedingJobDoesNotStarveNewerHealthyJob() throws Exception {
        AssetDetailResponse oldPdf = confirmAsset(ALICE, ALICE_NOTE, "oldest-slow.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));
        UUID oldJobId = jdbc.queryForObject(
                "SELECT job_id FROM asset_index_jobs WHERE asset_id = ?", UUID.class, oldPdf.getAssetId());
        // Make oldPdf strictly older in created_at and next_attempt_at
        jdbc.update("""
                UPDATE asset_index_jobs
                SET created_at = now() - interval '10 minutes',
                    next_attempt_at = now() - interval '10 minutes'
                WHERE job_id = ?
                """, oldJobId);

        AssetDetailResponse newPdf = confirmAsset(ALICE, ALICE_NOTE, "newer-healthy.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));
        UUID newJobId = jdbc.queryForObject(
                "SELECT job_id FROM asset_index_jobs WHERE asset_id = ?", UUID.class, newPdf.getAssetId());
        jdbc.update("""
                UPDATE asset_index_jobs
                SET created_at = now() - interval '5 minutes',
                    next_attempt_at = now() - interval '5 minutes'
                WHERE job_id = ?
                """, newJobId);

        AssetIndexProperties maintProps = new AssetIndexProperties(
                "pdf-index-v1", false, 1, 20, 5,
                java.time.Duration.ofSeconds(90), java.time.Duration.ofSeconds(180),
                java.time.Duration.ofSeconds(2), 5, 3, java.time.Duration.ofSeconds(1),
                10, java.time.Duration.ofSeconds(5), java.time.Duration.ofMinutes(5),
                java.time.Duration.ofSeconds(45), java.time.Duration.ofSeconds(5),
                false);
        AssetIndexWorker worker = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, maintProps, "maint-fair");

        // Old job always exceeds local maintenance budget (TIMEOUT < 180s batchTimeout); newer job succeeds immediately.
        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            if (oldJobId.toString().equals(req.jobId())) {
                throw BrainIndexCallException.of(BrainIndexCallException.Kind.TIMEOUT);
            }
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    "SUCCEEDED", "READY", 5, 5, 5, 0, 0, 5, List.of());
        }).when(brainIndexClient).indexBatch(any(), any());

        // Pass 1: claims oldest first -> times out locally -> deferred with 60s delay (retry=0) ->
        //         remaining budget still allows claiming newer job -> newer job completes READY!
        var res = worker.drainDueIndexBatchesBounded(4, 2_000L, 500L, 200L, 60_000L, System::nanoTime);
        assertThat(res.batchesProcessed()).isEqualTo(1);
        assertThat(res.jobsClaimed()).isEqualTo(2);
        assertThat(res.deferred()).isTrue();

        AssetIndexJob oldAfter = jobStore.findById(oldJobId).orElseThrow();
        assertThat(oldAfter.status()).isEqualTo(AssetIndexJobStatus.PENDING);
        assertThat(oldAfter.batchRetryCount()).isZero();
        assertThat(oldAfter.leaseOwner()).isNull();

        AssetIndexJob newAfter = jobStore.findById(newJobId).orElseThrow();
        assertThat(newAfter.status()).isEqualTo(AssetIndexJobStatus.READY);
        assertPublicIndexStatus(newPdf.getAssetId(), "READY", 5, 5);
    }

    @Test
    void productionSigningHonorsGcsDeadlineContextAndExhaustedRevokeDefersWithoutRemoteFailure() throws Exception {
        // 1a. Production Cloud Run ADC ComputeEngineCredentials transport is bound to DeadlineAwareHttpTransport
        //     so IAM signBlob RPCs honor GcsDeadlineContext at the network transport layer.
        com.google.auth.oauth2.ComputeEngineCredentials rawCec = com.google.auth.oauth2.ComputeEngineCredentials.create();
        com.google.auth.Credentials boundCreds = com.proovy.global.infra.gcs.GcsServiceImpl.bindDeadlineTransport(rawCec);
        assertThat(boundCreds).isInstanceOf(com.google.auth.oauth2.ComputeEngineCredentials.class);
        var boundCec = (com.google.auth.oauth2.ComputeEngineCredentials) boundCreds;
        assertThat(boundCec.toBuilder().getHttpTransportFactory().create())
                .isInstanceOf(com.proovy.global.infra.gcs.DeadlineAwareHttpTransport.class);

        // 1b. Real GcsServiceImpl.generatePresignedReadUrl under active GcsDeadlineContext must abort AND actually
        //     interrupt the signing worker thread (not leave an orphaned CompletableFuture supplier running).
        java.util.concurrent.atomic.AtomicBoolean workerInterrupted = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.CountDownLatch workerExited = new java.util.concurrent.CountDownLatch(1);
        com.google.cloud.storage.Storage slowStorage = org.mockito.Mockito.mock(com.google.cloud.storage.Storage.class);
        when(slowStorage.getOptions()).thenReturn(null);
        when(slowStorage.signUrl(any(), anyLong(), any(), any(com.google.cloud.storage.Storage.SignUrlOption[].class)))
                .thenAnswer(inv -> {
                    try {
                        Thread.sleep(2_000);
                    } catch (InterruptedException ie) {
                        workerInterrupted.set(true);
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("interrupted", ie);
                    } finally {
                        workerExited.countDown();
                    }
                    return java.net.URI.create("https://storage.googleapis.com/late-url").toURL();
                });
        var realGcsService = new com.proovy.global.infra.gcs.GcsServiceImpl(
                slowStorage, "proovy-test-bucket", "", com.proovy.global.infra.gcs.GcsLocalSigning.disabled());

        long t0 = System.nanoTime();
        try (var ignored = com.proovy.global.infra.gcs.GcsDeadlineContext.scopeBudgetMs(150L)) {
            assertThatThrownBy(() -> realGcsService.generatePresignedReadUrl("users/1/test.pdf", 5))
                    .isInstanceOf(com.proovy.global.maintenance.DbDeadlineSupport.DeadlineExceededException.class);
        }
        long signElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertThat(signElapsedMs).isLessThan(500L);
        assertThat(workerExited.await(1, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(workerInterrupted.get()).isTrue();

        // 1c. SDK wrapping an IAM timeout into StorageException once the deadline has expired maps to
        //     typed DeadlineExceededException (fault-free deferral) and never leaks a signing permit.
        com.google.cloud.storage.Storage wrappedTimeoutStorage =
                org.mockito.Mockito.mock(com.google.cloud.storage.Storage.class);
        when(wrappedTimeoutStorage.getOptions()).thenReturn(null);
        when(wrappedTimeoutStorage.signUrl(any(), anyLong(), any(),
                any(com.google.cloud.storage.Storage.SignUrlOption[].class)))
                .thenAnswer(inv -> {
                    Thread.sleep(160);
                    throw new com.google.cloud.storage.StorageException(
                            0, "IAM signBlob timed out", new java.net.SocketTimeoutException("deadline"));
                });
        var wrappedTimeoutGcs = new com.proovy.global.infra.gcs.GcsServiceImpl(
                wrappedTimeoutStorage, "proovy-test-bucket", "", com.proovy.global.infra.gcs.GcsLocalSigning.disabled());
        try (var ignored = com.proovy.global.infra.gcs.GcsDeadlineContext.scopeBudgetMs(120L)) {
            assertThatThrownBy(() -> wrappedTimeoutGcs.generatePresignedReadUrl("users/1/wrapped.pdf", 5))
                    .isInstanceOf(com.proovy.global.maintenance.DbDeadlineSupport.DeadlineExceededException.class);
        }
        // Subsequent bounded signing still acquires a permit (no leaked permits across timeouts).
        com.google.cloud.storage.Storage fastStorage = org.mockito.Mockito.mock(com.google.cloud.storage.Storage.class);
        when(fastStorage.getOptions()).thenReturn(null);
        when(fastStorage.signUrl(any(), anyLong(), any(), any(com.google.cloud.storage.Storage.SignUrlOption[].class)))
                .thenReturn(java.net.URI.create("https://storage.googleapis.com/ok-url").toURL());
        var fastGcs = new com.proovy.global.infra.gcs.GcsServiceImpl(
                fastStorage, "proovy-test-bucket", "", com.proovy.global.infra.gcs.GcsLocalSigning.disabled());
        for (int i = 0; i < 6; i++) {
            try (var ignored = com.proovy.global.infra.gcs.GcsDeadlineContext.scopeBudgetMs(1_000L)) {
                assertThat(fastGcs.generatePresignedReadUrl("users/1/ok.pdf", 5))
                        .isEqualTo("https://storage.googleapis.com/ok-url");
            }
        }

        // 1d. Stepped clock expiring during clientForRemainingBudget() setup OR during final validation
        //     must throw typed DeadlineExceededException (retry-neutral), never plain BusinessException.
        java.util.concurrent.atomic.AtomicInteger setupTicks = new java.util.concurrent.atomic.AtomicInteger();
        long baseNanos = 1_000_000_000L;
        long setupDeadline = baseNanos + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(50L);
        java.util.function.LongSupplier setupExpiryClock = () -> setupTicks.getAndIncrement() == 0
                ? baseNanos
                : setupDeadline + 1_000_000L;
        try (var ignored = com.proovy.global.infra.gcs.GcsDeadlineContext.scope(setupDeadline, setupExpiryClock)) {
            assertThatThrownBy(() -> fastGcs.generatePresignedReadUrl("users/1/setup-expired.pdf", 5))
                    .isInstanceOf(com.proovy.global.maintenance.DbDeadlineSupport.DeadlineExceededException.class);
        }

        java.util.concurrent.atomic.AtomicLong finalValClock = new java.util.concurrent.atomic.AtomicLong(baseNanos);
        long finalValDeadline = baseNanos + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(500L);
        com.google.cloud.storage.Storage lateUrlStorage = org.mockito.Mockito.mock(com.google.cloud.storage.Storage.class);
        when(lateUrlStorage.getOptions()).thenReturn(null);
        when(lateUrlStorage.signUrl(any(), anyLong(), any(),
                any(com.google.cloud.storage.Storage.SignUrlOption[].class)))
                .thenAnswer(inv -> {
                    finalValClock.set(finalValDeadline + 1_000_000L);
                    return java.net.URI.create("https://storage.googleapis.com/late-after-expiry").toURL();
                });
        var lateUrlGcs = new com.proovy.global.infra.gcs.GcsServiceImpl(
                lateUrlStorage, "proovy-test-bucket", "", com.proovy.global.infra.gcs.GcsLocalSigning.disabled());
        try (var ignored = com.proovy.global.infra.gcs.GcsDeadlineContext.scope(finalValDeadline, finalValClock::get)) {
            assertThatThrownBy(() -> lateUrlGcs.generatePresignedReadUrl("users/1/final-expired.pdf", 5))
                    .isInstanceOf(com.proovy.global.maintenance.DbDeadlineSupport.DeadlineExceededException.class);
        }

        // 2a. Configured remote transport TIMEOUT arriving INSIDE the write reserve window
        //     (past workDeadline = 800ms, still before total deadline = 1000ms) must preserve TIMEOUT
        //     and increment durable retry/backoff instead of deferring as local exhaustion.
        long remoteTimeoutOutboxId = revokeOutboxStore.enqueueInCurrentTx(ALICE_NOTE, 99887L, null, "asset_deleted");
        long revokeBaseNanos = System.nanoTime();
        java.util.concurrent.atomic.AtomicLong revokeClock = new java.util.concurrent.atomic.AtomicLong(revokeBaseNanos);
        doAnswer(inv -> {
            // Advance clock to 850ms (50ms past 800ms work cutoff, 150ms left in 200ms write reserve)
            revokeClock.set(revokeBaseNanos + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(850L));
            throw BrainIndexCallException.of(BrainIndexCallException.Kind.TIMEOUT);
        }).when(brainIndexClient).revoke(any(), any());

        var remoteTimeoutRes = coordinationService.drainDueRevokesBounded(5, 1_000L, revokeClock::get);
        assertThat(remoteTimeoutRes.completed()).isZero();
        assertThat(remoteTimeoutRes.deferred()).isFalse();

        var remoteRow = jdbc.queryForMap(
                "SELECT status, attempt_count, lease_owner, last_error FROM asset_index_revoke_outbox WHERE id = ?",
                remoteTimeoutOutboxId);
        assertThat(remoteRow.get("status")).isEqualTo("PENDING");
        assertThat(remoteRow.get("attempt_count")).isEqualTo(1);
        assertThat(remoteRow.get("lease_owner")).isNull();
        assertThat(remoteRow.get("last_error")).isEqualTo("TIMEOUT");

        // 2b. Typed CALLER_BUDGET_EXCEEDED releases lease cleanly without recording a remote failure or attempt_count++.
        long budgetOutboxId = revokeOutboxStore.enqueueInCurrentTx(ALICE_NOTE, 99888L, null, "asset_deleted");
        org.mockito.Mockito.doThrow(BrainIndexCallException.of(BrainIndexCallException.Kind.CALLER_BUDGET_EXCEEDED))
                .when(brainIndexClient).revoke(any(), any());

        var revokeRes = coordinationService.drainDueRevokesBounded(5, 10_000L, System::nanoTime);
        assertThat(revokeRes.completed()).isZero();
        assertThat(revokeRes.deferred()).isTrue();

        var budgetRow = jdbc.queryForMap(
                "SELECT status, attempt_count, lease_owner, last_error FROM asset_index_revoke_outbox WHERE id = ?",
                budgetOutboxId);
        assertThat(budgetRow.get("status")).isEqualTo("PENDING");
        assertThat(budgetRow.get("attempt_count")).isEqualTo(0);
        assertThat(budgetRow.get("lease_owner")).isNull();
        assertThat(budgetRow.get("last_error")).isNull();
    }

    @Test
    void deleteAssetReturnsWithoutBlockingOnSlowBrainRevoke() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "async-delete.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));
        java.util.concurrent.CountDownLatch revokeEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseRevoke = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> revokeThreadName = new java.util.concurrent.atomic.AtomicReference<>();

        doAnswer(inv -> {
            BrainIndexWire.RevokeRequest req = inv.getArgument(0);
            revokeThreadName.set(Thread.currentThread().getName());
            revokeEntered.countDown();
            releaseRevoke.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return new BrainIndexWire.RevokeResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.noteId(), req.assetId(), req.jobId(),
                    "asset", "REVOKED", false, 0);
        }).when(brainIndexClient).revoke(any());

        // DELETE 호출은 Brain revoke 완료를 기다리지 않고 즉시 반환되어야 한다
        assetsService.deleteAsset(ALICE, pdf.getAssetId());
        assertThat(revokeEntered.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(revokeThreadName.get()).startsWith("asset-index-revoke-dispatch-");

        releaseRevoke.countDown();
        assertThat(awaitRevokeOutboxStatus(pdf.getAssetId(), "COMPLETED")).isEqualTo("COMPLETED");
    }

    @Test
    void expiredLeaseGrantDoesNotCancelRecoverableJobAndAllowsTakeover() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "expired-grant.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));
        AssetIndexWorker worker1 = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-exp-1");
        AssetIndexWorker worker2 = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-exp-2");

        AssetIndexJob claim1 = worker1.claimNext().orElseThrow();
        // grant 조회 직전 lease가 만료됨(자산은 여전히 ACTIVE)
        jdbc.update("UPDATE asset_index_jobs SET lease_expires_at = now() - interval '2 seconds' WHERE job_id = ?",
                claim1.jobId());

        AssetIndexWorker.BatchStepResult staleResult = worker1.executeSingleBatch(claim1, 5);
        assertThat(staleResult.fencedOut()).isTrue();
        assertThat(staleResult.nextJob()).isNull();
        verifyNoInteractions(brainIndexClient);

        // CANCELED로 사라지지 않고 RUNNING(만료 상태)으로 남아 새 워커가 정상 인수·완료한다
        assertThat(jobStore.findById(claim1.jobId()).orElseThrow().status()).isEqualTo(AssetIndexJobStatus.RUNNING);

        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    "SUCCEEDED", "READY", 5, 5, 5, 0, 0, 0, List.of());
        }).when(brainIndexClient).indexBatch(any());

        assertThat(worker2.processNextAvailableJob()).isTrue();
        assertPublicIndexStatus(pdf.getAssetId(), "READY", 5, 5);
    }

    @Test
    void incompleteFinalRangeAckIsRejectedAndFirstBatchStartsAtFivePagesBeforeTextAcceleration() throws Exception {
        // 운영 기본값: Server batch-timeout(180s) > Brain scan deadline(120s), 첫 배치 <= 5쪽
        assertThat(indexProperties.batchTimeout()).isGreaterThan(java.time.Duration.ofSeconds(120));
        assertThat(indexProperties.batchTimeout()).isEqualTo(java.time.Duration.ofSeconds(180));
        assertThat(indexProperties.scanBatchSize()).isLessThanOrEqualTo(5);

        // 1. 2.24 배치 예산: 30쪽 텍스트 PDF는 첫 배치 1..5(5쪽) -> 텍스트 확인 후 6..25(20쪽) -> 26..30(5쪽)
        AssetDetailResponse textPdf = confirmAsset(ALICE, ALICE_NOTE, "budget-text.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(30));
        java.util.List<String> ranges = new java.util.ArrayList<>();
        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            ranges.add(req.startPage() + ".." + req.endPage());
            boolean done = req.endPage() >= req.totalPages();
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    "SUCCEEDED", done ? "READY" : "INDEXING",
                    req.endPage(), req.endPage(), req.endPage(), 0, 0, 0, List.of());
        }).when(brainIndexClient).indexBatch(any());

        AssetIndexWorker worker = new AssetIndexWorker(
                jobStore, grantProvider, coordinationService, brainIndexClientProvider, indexProperties, "worker-budget");
        assertThat(worker.processNextAvailableJob()).isTrue();
        assertThat(ranges).containsExactly("1..5", "6..25", "26..30");
        assertPublicIndexStatus(textPdf.getAssetId(), "READY", 30, 30);

        // 2. 마지막 구간에서 processed_pages < total_pages + INDEXING 응답은 절대 READY로 승격되지 않는다
        AssetDetailResponse incompletePdf = confirmAsset(ALICE, ALICE_NOTE, "incomplete-final.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));
        doAnswer(inv -> {
            BrainIndexWire.BatchRequest req = inv.getArgument(0);
            return new BrainIndexWire.BatchResponse(
                    BrainIndexWire.CONTRACT_VERSION, req.jobId(), req.noteId(), req.assetId(), req.sha256(),
                    req.extractionVersion(), req.startPage(), req.endPage(), req.totalPages(),
                    "SUCCEEDED", "INDEXING", 2, 2, 2, 0, 0, 0, List.of());
        }).when(brainIndexClient).indexBatch(any());

        assertThat(worker.processNextAvailableJob()).isTrue();
        assertPublicIndexStatus(incompletePdf.getAssetId(), "FAILED", 0, 5);
    }

    @Test
    void multipleJobProjectionSelectsAuthoritativeIndexJobIdWithoutExposingOnPublicDtos() throws Exception {
        AssetDetailResponse pdf = confirmAsset(ALICE, ALICE_NOTE, "multi-gen.pdf", "application/pdf",
                AssetPurpose.NOTE_ASSET, createPdf(5));
        UUID olderJobId = jdbc.queryForObject(
                "SELECT job_id FROM asset_index_jobs WHERE asset_id = ?", UUID.class, pdf.getAssetId());
        String sha = jdbc.queryForObject(
                "SELECT sha256 FROM assets WHERE id = ?", String.class, pdf.getAssetId());

        // 1차 job을 과거 시각의 FAILED로 마감하고, 2차 job을 최신 READY로 삽입
        jdbc.update("""
                UPDATE asset_index_jobs
                SET status = 'FAILED', created_at = now() - interval '10 minutes', completed_at = now() - interval '9 minutes'
                WHERE job_id = ?
                """, olderJobId);
        UUID newerJobId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO asset_index_jobs (
                    job_id, note_id, asset_id, user_id, sha256, extraction_version, total_pages,
                    status, next_page, processed_pages, indexed_pages, succeeded_pages, limited_pages, failed_pages,
                    created_at, updated_at, completed_at
                )
                VALUES (?, ?, ?, ?, ?, ?, 5, 'READY', 6, 5, 5, 5, 0, 0, now(), now(), now())
                """, newerJobId, ALICE_NOTE, pdf.getAssetId(), ALICE, sha, indexProperties.extractionVersion());

        List<RunSnapshotSources.ActiveNotePdfRow> rows = snapshotSources.activeNotePdfs(ALICE_NOTE, 20);
        RunSnapshotSources.ActiveNotePdfRow projected = rows.stream()
                .filter(r -> r.assetId() == pdf.getAssetId()).findFirst().orElseThrow();
        assertThat(projected.indexJobStatus()).isEqualTo("READY");
        assertThat(projected.indexJobId()).isEqualTo(newerJobId);

        // 공개 DTO JSON에는 indexJobId / index_job_id가 절대 노출되지 않는다
        AssetDetailResponse detail = assetsService.getAssetDetail(ALICE, pdf.getAssetId());
        assertThat(detail.getIndexStatus()).isEqualTo("READY");
        String publicJson = new com.fasterxml.jackson.databind.ObjectMapper()
                .findAndRegisterModules()
                .writeValueAsString(detail);
        assertThat(publicJson).doesNotContain("indexJobId").doesNotContain("index_job_id")
                .doesNotContain(newerJobId.toString());
    }

    private String awaitRevokeOutboxStatus(Long assetId, String expectedStatus) throws InterruptedException {
        String status = null;
        for (int i = 0; i < 40; i++) {
            status = jdbc.queryForObject(
                    "SELECT status FROM asset_index_revoke_outbox WHERE asset_id = ?", String.class, assetId);
            if (expectedStatus.equals(status)) {
                return status;
            }
            Thread.sleep(50);
        }
        return status;
    }

    private void awaitRevokeAttemptCount(Long assetId, int minAttempts) throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            Integer attempts = jdbc.queryForObject(
                    "SELECT attempt_count FROM asset_index_revoke_outbox WHERE asset_id = ?", Integer.class, assetId);
            if (attempts != null && attempts >= minAttempts) {
                return;
            }
            Thread.sleep(50);
        }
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
