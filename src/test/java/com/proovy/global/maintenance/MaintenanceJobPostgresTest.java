package com.proovy.global.maintenance;

import static com.proovy.support.db.ProductRows.ALICE;
import static com.proovy.support.db.ProductRows.ALICE_NOTE;
import static com.proovy.support.db.ProductRows.BOB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.proovy.ProovyApiApplication;
import com.proovy.domain.asset.dto.request.UploadUrlRequest;
import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.entity.AssetThumbnailJob;
import com.proovy.domain.asset.entity.StorageReconcileState;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.repository.AssetThumbnailJobRepository;
import com.proovy.domain.asset.repository.StorageCleanupOutboxRepository;
import com.proovy.domain.asset.repository.StorageReconcileStateRepository;
import com.proovy.domain.asset.service.AssetsService;
import com.proovy.domain.asset.service.StorageCleanupOutboxService;
import com.proovy.domain.conversation.repository.TurnAttachmentRepository;
import com.proovy.domain.credit.entity.CreditBalance;
import com.proovy.domain.credit.repository.CreditBalanceRepository;
import com.proovy.domain.credit.service.CreditBalanceService;
import com.proovy.domain.run.coordinator.RunCoordinator;
import com.proovy.domain.user.entity.PlanType;
import com.proovy.domain.user.entity.User;
import com.proovy.domain.user.entity.UserPlan;
import com.proovy.domain.user.repository.UserPlanRepository;
import com.proovy.domain.user.repository.UserRepository;
import com.proovy.domain.user.service.SubscriptionService;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.gcs.GcsService;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import com.proovy.global.response.ErrorCode;
import com.proovy.support.db.PostgresTestDatabase;
import java.io.ByteArrayOutputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.WebApplicationContext;

/**
 * Task 2.39 PostgreSQL 통합 검증:
 * - 영속 GCS 대조 커서(storage_reconcile_state)가 인스턴스 재기동 이후에도 다음 페이지를 이어 스캔함
 * - 비동기 PDF 썸네일 영속 작업(asset_thumbnail_jobs)이 SIGTERM/중단 후 재개되고 고아 객체가 남지 않음
 * - 512MiB 노트 쿼터가 만료 무lease PENDING은 제외하고 활성/레거시 승격 중 PENDING은 포함함
 * - 구독 on-demand 수렴과 저빈도 유지보수 배치, 일일 크레딧 지연 초기화와 안전 스윕 간 일관성
 * - MaintenanceJobRunner가 웹 서버 없이(web-application-type=none) 멱등 실행 후 Exit 0으로 정상 종료함
 */
@Tag("postgres")
@ActiveProfiles({"test", "maintenance-job"})
@SpringBootTest(
        classes = ProovyApiApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "gcs.project-id=proovy-test",
                "gcs.bucket=proovy-local-assets",
                "gcs.endpoint=http://127.0.0.1:1",
                "spring.data.redis.host=127.0.0.1",
                "spring.data.redis.port=1",
                "proovy.maintenance.job.auto-close-context=false",
                "proovy.maintenance.job.exit-jvm-on-complete=false"
        })
class MaintenanceJobPostgresTest {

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

    @Autowired ConfigurableApplicationContext applicationContext;
    @Autowired MaintenanceJobRunner maintenanceJobRunner;
    @Autowired AssetsService assetsService;
    @Autowired AssetRepository assetRepository;
    @Autowired AssetThumbnailJobRepository thumbnailJobRepository;
    @Autowired StorageCleanupOutboxRepository outboxRepository;
    @Autowired StorageReconcileStateRepository reconcileStateRepository;
    @Autowired StorageCleanupOutboxService storageCleanupOutboxService;
    @Autowired TurnAttachmentRepository turnAttachmentRepository;
    @Autowired ThumbnailService thumbnailService;
    @Autowired SubscriptionService subscriptionService;
    @Autowired CreditBalanceService creditBalanceService;
    @Autowired UserRepository userRepository;
    @Autowired UserPlanRepository userPlanRepository;
    @Autowired CreditBalanceRepository creditBalanceRepository;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbcTemplate;
    @MockitoBean GcsService gcsService;

    @Test
    void maintenanceJobContextBootsWithoutWebServerOrSchedulersAndRunsIdempotently() {
        assertThat(applicationContext).isNotInstanceOf(WebApplicationContext.class);
        assertThat(applicationContext.getBeansOfType(InProcessMaintenanceSchedulers.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(RunCoordinator.class)).isEmpty();

        // 기동 시 ApplicationRunner로 1회 실행되어 Exit 0을 기록한다
        assertThat(maintenanceJobRunner.getExitCode()).isZero();
        MaintenanceJobRunner.MaintenanceRunReport firstReport = maintenanceJobRunner.getLastReport();
        assertThat(firstReport).isNotNull();
        assertThat(firstReport.exitCode()).isZero();
        assertThat(firstReport.failedSteps()).isEmpty();
        assertThat(firstReport.completedSteps()).containsExactly(
                "thumbnail-jobs",
                "storage-cleanup-and-reconcile",
                "ocr-timeout",
                "subscription-plan-transitions",
                "subscription-auto-renewals",
                "daily-credit-safety-sweep");

        // 2회 재실행해도 멱등하게 Exit 0으로 완료된다
        MaintenanceJobRunner.MaintenanceRunReport secondReport = maintenanceJobRunner.executeMaintenancePass();
        assertThat(secondReport.exitCode()).isZero();
        assertThat(secondReport.failedSteps()).isEmpty();
    }

    @Test
    void standaloneProdMaintenanceJobProfileAutoClosesContextWithExitZeroWithoutWebServer() {
        String dbUrl = db.jdbcUrl() + (db.jdbcUrl().contains("?") ? "&sslmode=disable" : "?sslmode=disable");
        ConfigurableApplicationContext jobContext = new SpringApplicationBuilder(
                ProovyApiApplication.class, StubGcsConfig.class)
                .run(
                        "--spring.profiles.active=prod,maintenance-job",
                        "--spring.datasource.url=" + dbUrl,
                        "--spring.datasource.username=" + PostgresTestDatabase.adminUser(),
                        "--spring.datasource.password=" + PostgresTestDatabase.adminPassword(),
                        "--gcs.project-id=proovy-test",
                        "--gcs.bucket=proovy-local-assets",
                        "--gcs.endpoint=http://127.0.0.1:1",
                        "--spring.data.redis.host=127.0.0.1",
                        "--spring.data.redis.port=1",
                        "--proovy.maintenance.job.auto-close-context=true",
                        "--proovy.maintenance.job.exit-jvm-on-complete=false");

        // 웹 서버 없이 기동되어 MaintenanceJobRunner 실행 후 ApplicationReadyEvent에서 컨텍스트가 자동 종료된다
        assertThat(jobContext).isNotInstanceOf(WebApplicationContext.class);
        assertThat(jobContext.isActive()).isFalse();
    }

    @Test
    void inProcessSchedulerSwitchDisablesScheduledBeanWhenFalse() {
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(
                ProovyApiApplication.class, StubGcsConfig.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--spring.profiles.active=test",
                        "--spring.datasource.url=" + db.jdbcUrl(),
                        "--spring.datasource.username=" + PostgresTestDatabase.adminUser(),
                        "--spring.datasource.password=" + PostgresTestDatabase.adminPassword(),
                        "--gcs.project-id=proovy-test",
                        "--gcs.bucket=proovy-local-assets",
                        "--gcs.endpoint=http://127.0.0.1:1",
                        "--jwt.secret=test-jwt-secret-test-jwt-secret-0123456789",
                        "--oauth.kakao.client-id=test",
                        "--oauth.kakao.client-secret=test",
                        "--openrouter.api.key=test",
                        "--spring.data.redis.host=127.0.0.1",
                        "--spring.data.redis.port=1",
                        "--proovy.in-process-schedulers-enabled=false",
                        "--proovy.run.coordinator.enabled=false");
        try {
            assertThat(ctx.getBeansOfType(InProcessMaintenanceSchedulers.class)).isEmpty();
        } finally {
            SpringApplication.exit(ctx);
        }
    }

    @Test
    void persistentReconcileCursorResumesFromNextPageAcrossServiceRestart() {
        jdbcTemplate.update("DELETE FROM storage_reconcile_state");
        Instant now = Instant.now();
        int pageSize = 200;

        String orphanPage1 = "users/1001/notes/2001/confirmed/uuid-persist-p1_a.png";
        String orphanPage3 = "users/1001/notes/2001/thumbnails/uuid-persist-p3-12345678_t2_thumb.jpg";
        String legacyThumb = "users/1001/notes/2001/thumbnails/uuid-persist-legacy_thumb.jpg";

        GcsService freshGcs = mock(GcsService.class);
        when(freshGcs.listObjectsPage("users/", null, pageSize))
                .thenReturn(new GcsService.ListedBlobPage(
                        List.of(new GcsService.ListedBlob(orphanPage1, 1001L, now)), "tok-page-2"));
        when(freshGcs.listObjectsPage("users/", "tok-page-2", pageSize))
                .thenReturn(new GcsService.ListedBlobPage(List.of(), "tok-page-3"));
        when(freshGcs.listObjectsPage("users/", "tok-page-3", pageSize))
                .thenReturn(new GcsService.ListedBlobPage(
                        List.of(
                                new GcsService.ListedBlob(orphanPage3, 1003L, now),
                                new GcsService.ListedBlob(legacyThumb, 1004L, now)),
                        null));

        // 인스턴스 1: 최대 2페이지만 스캔하고 tok-page-3을 DB(storage_reconcile_state)에 영속화한다
        StorageCleanupOutboxService instance1 = new StorageCleanupOutboxService(
                outboxRepository, assetRepository, turnAttachmentRepository,
                reconcileStateRepository, freshGcs, transactionManager);
        instance1.reconcileOrphanStorageObjects(2, 15_000L);

        verify(freshGcs).deleteFile(orphanPage1, 1001L);
        verify(freshGcs, never()).deleteFile(orphanPage3, 1003L);
        StorageReconcileState persistedAfterRun1 = reconcileStateRepository
                .findById("orphan_storage_reconciler").orElseThrow();
        assertThat(persistedAfterRun1.getPageToken()).isEqualTo("tok-page-3");

        // 인스턴스 2(재기동 시뮬레이션 - 인메모리 상태 0): DB 커서 tok-page-3부터 이어 읽어 뒷페이지 고아를 수거한다
        StorageCleanupOutboxService instance2 = new StorageCleanupOutboxService(
                outboxRepository, assetRepository, turnAttachmentRepository,
                reconcileStateRepository, freshGcs, transactionManager);
        instance2.reconcileOrphanStorageObjects(2, 15_000L);

        verify(freshGcs).deleteFile(orphanPage3, 1003L);
        verify(freshGcs, never()).deleteFile(legacyThumb);
        verify(freshGcs, never()).deleteFile(legacyThumb, 1004L);

        StorageReconcileState persistedAfterRun2 = reconcileStateRepository
                .findById("orphan_storage_reconciler").orElseThrow();
        assertThat(persistedAfterRun2.getPageToken()).isNull();
        assertThat(persistedAfterRun2.getLastCompletedAt()).isNotNull();
    }

    @Test
    void interruptedAsyncPdfThumbnailResumesInMaintenanceJobWithoutLeavingOrphans() throws Exception {
        byte[] pdfBytes = createSimplePdf(1);
        String confirmedKey = "users/1001/notes/2001/confirmed/uuid-durable-pdf_doc.pdf";
        Asset pdfAsset = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("durable.pdf")
                .fileSize((long) pdfBytes.length)
                .mimeType("application/pdf")
                .objectKey(confirmedKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .build());
        jdbcTemplate.update("UPDATE assets SET ocr_status = 'processing' WHERE id = ?", pdfAsset.getId());

        // 시나리오: 1차 시도가 안전망 outbox 등록 + GCS 업로드 직후 SIGTERM으로 중단되어
        // 고아 썸네일 키(abandonedThumbKey)와 만료된 RUNNING 작업이 DB에 남은 상황 재현
        String abandonedThumbKey = ThumbnailService.generateTrackedThumbnailS3Key(confirmedKey, "1111aaaa");
        var abandonedHandle = thumbnailService.claimAsyncThumbnailSafetyHandle(pdfAsset.getId(), abandonedThumbKey);
        assertThat(abandonedHandle).isNotNull();

        jdbcTemplate.update("""
                INSERT INTO asset_thumbnail_jobs (
                    asset_id, status, attempts, max_attempts, next_attempt_at, claimed_until, claim_token
                ) VALUES (?, 'RUNNING', 0, 5, ?, ?, ?)
                """,
                pdfAsset.getId(),
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(5)),
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                "crashed-worker-token");

        // 1차 시도의 안전망 outbox가 만기 도래 상태
        jdbcTemplate.update(
                "UPDATE storage_cleanup_outbox SET not_before = ? WHERE id IN (?, ?)",
                Timestamp.valueOf(LocalDateTime.now().minusSeconds(10)),
                abandonedHandle.primaryOutboxId(),
                abandonedHandle.followUpOutboxId());

        when(gcsService.readFileBytesBounded(eq(confirmedKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(pdfBytes);

        try {
            MaintenanceJobRunner.MaintenanceRunReport report = maintenanceJobRunner.executeMaintenancePass();
            assertThat(report.exitCode()).isZero();
            assertThat(report.thumbnailJobsProcessed()).isGreaterThanOrEqualTo(1);

            Asset recovered = assetRepository.findById(pdfAsset.getId()).orElseThrow();
            assertThat(recovered.getThumbnailObjectKey())
                    .isNotNull()
                    .endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX)
                    .isNotEqualTo(abandonedThumbKey);
            assertThat(recovered.getPendingThumbnailObjectKey()).isNull();
            assertThat(recovered.getOcrStatus()).isEqualTo(Asset.OcrStatus.completed);

            AssetThumbnailJob finishedJob = thumbnailJobRepository.findByAssetId(pdfAsset.getId()).orElseThrow();
            assertThat(finishedJob.getStatus()).isEqualTo(AssetThumbnailJob.Status.SUCCEEDED);
            assertThat(finishedJob.getClaimToken()).isNull();

            // 1차 크래시로 남은 고아 썸네일은 primary/followUp 안전망 outbox로 모두 수거되고, 2차 성공 썸네일은 보존된다
            verify(gcsService, times(2)).deleteFile(abandonedThumbKey);
            verify(gcsService, never()).deleteFile(recovered.getThumbnailObjectKey());
            assertThat(outboxRepository.findAll())
                    .extracting("objectKey")
                    .doesNotContain(abandonedThumbKey, recovered.getThumbnailObjectKey());
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-durable-pdf%");
            assetRepository.findById(pdfAsset.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void confirmUploadPersistsDurablePdfThumbnailJobThatRecoversAfterPostCommitCrash() throws Exception {
        byte[] pdfBytes = createSimplePdf(1);
        String stagingKey = "users/1001/notes/2001/assets/uuid-confirm-durable_doc.pdf";
        Asset pendingPdf = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("confirm-durable.pdf")
                .fileSize((long) pdfBytes.length)
                .mimeType("application/pdf")
                .objectKey(stagingKey)
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .purpose(AssetPurpose.NOTE_ASSET)
                .build());

        when(gcsService.readFileBytesBoundedPinned(eq(stagingKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(new GcsService.PinnedBlobBytes(pdfBytes, 1201L));
        // 커밋 직후 @Async가 첫 시도에 SIGTERM/GCS 일시 오류로 실패한 상황을 재현하고,
        // 이후 유지보수 Job 재개 시 정상 바이트를 반환하도록 스터빙한다.
        when(gcsService.readFileBytesBounded(
                org.mockito.ArgumentMatchers.argThat(k -> k != null && k.contains("uuid-confirm-durable")),
                anyLong(),
                eq(ErrorCode.ASSET4002)))
                .thenThrow(new BusinessException(ErrorCode.COMMON500))
                .thenReturn(pdfBytes);

        try {
            assetsService.confirmUpload(ALICE, pendingPdf.getId());

            // @Async 첫 실패 반영까지 잠시 대기해 영속 작업 행이 DB에 기록되었음을 확인한다
            long waitDeadline = System.currentTimeMillis() + 5_000L;
            AssetThumbnailJob job = null;
            while (System.currentTimeMillis() < waitDeadline) {
                job = thumbnailJobRepository.findByAssetId(pendingPdf.getId()).orElse(null);
                if (job != null && job.getStatus() == AssetThumbnailJob.Status.PENDING && job.getAttempts() >= 1) {
                    break;
                }
                Thread.sleep(50L);
            }
            assertThat(job).isNotNull();
            assertThat(job.getStatus()).isEqualTo(AssetThumbnailJob.Status.PENDING);

            // 백오프 만기 도래 후 유지보수 Job이 PDF 썸네일을 재개·완료한다
            jdbcTemplate.update(
                    "UPDATE asset_thumbnail_jobs SET next_attempt_at = ? WHERE asset_id = ?",
                    Timestamp.valueOf(LocalDateTime.now().minusSeconds(10)),
                    pendingPdf.getId());

            MaintenanceJobRunner.MaintenanceRunReport report = maintenanceJobRunner.executeMaintenancePass();
            assertThat(report.exitCode()).isZero();

            Asset recovered = assetRepository.findById(pendingPdf.getId()).orElseThrow();
            assertThat(recovered.getThumbnailObjectKey())
                    .isNotNull()
                    .endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX);
            assertThat(recovered.getOcrStatus()).isEqualTo(Asset.OcrStatus.completed);
            AssetThumbnailJob doneJob = thumbnailJobRepository.findByAssetId(pendingPdf.getId()).orElseThrow();
            assertThat(doneJob.getStatus()).isEqualTo(AssetThumbnailJob.Status.SUCCEEDED);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-confirm-durable%");
            assetRepository.findById(pendingPdf.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void noteQuotaExcludesExpiredUnleasedPendingButCountsActiveAndLegacyPromotions() {
        when(gcsService.generatePresignedUploadUrl(anyString(), anyString(), any(Integer.class)))
                .thenReturn("https://example.test/upload");

        // 1) 만료되었지만 활성 lease를 가진 500MiB PENDING은 수거되지 않고 512MiB 쿼터에 포함되어야 한다
        Asset activeLeaseExpired = Asset.builder()
                .userId(ALICE)
                .noteId(ALICE_NOTE)
                .fileName("active-lease-500m.pdf")
                .fileSize(500L * 1024 * 1024)
                .mimeType("application/pdf")
                .objectKey("users/1001/notes/2001/assets/uuid-quota-active_500m.pdf")
                .source(Asset.AssetSource.upload)
                .status(AssetStatus.PENDING)
                .purpose(AssetPurpose.NOTE_ASSET)
                .uploadExpiresAt(LocalDateTime.now().minusMinutes(20))
                .build();
        activeLeaseExpired.claimPromotionIntent(
                "users/1001/notes/2001/confirmed/uuid-quota-active-abc.pdf",
                "users/1001/notes/2001/assets/uuid-quota-active_500m.pdf",
                10L,
                LocalDateTime.now().plusMinutes(5),
                null);
        activeLeaseExpired = assetRepository.saveAndFlush(activeLeaseExpired);

        Asset legacyIntentExpired = null;
        Long newlyIssuedId = null;
        try {
            assertThatThrownBy(() -> assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                    ALICE_NOTE, "overflow-15m.pdf", "application/pdf", 15L * 1024 * 1024, AssetPurpose.NOTE_ASSET)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.STORAGE4005);
            assertThat(assetRepository.findById(activeLeaseExpired.getId())).isPresent();

            // 2) 만료되고 lease가 만료된(무효 lease) 500MiB PENDING은 자동 수거·쿼터 제외되어 새 15MiB 발급이 성공한다
            jdbcTemplate.update(
                    "UPDATE assets SET promotion_claimed_until = ? WHERE id = ?",
                    Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                    activeLeaseExpired.getId());
            var issued = assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                    ALICE_NOTE, "allowed-15m.pdf", "application/pdf", 15L * 1024 * 1024, AssetPurpose.NOTE_ASSET));
            newlyIssuedId = issued.getAssetId();
            assertThat(assetRepository.findById(activeLeaseExpired.getId())).isEmpty();

            // 3) 만료되었지만 구버전 무토큰/무lease 승격 intent가 남아 있는 500MiB PENDING도 쿼터에 포함되어야 한다
            assetRepository.deleteById(newlyIssuedId);
            newlyIssuedId = null;
            legacyIntentExpired = Asset.builder()
                    .userId(ALICE)
                    .noteId(ALICE_NOTE)
                    .fileName("legacy-500m.pdf")
                    .fileSize(500L * 1024 * 1024)
                    .mimeType("application/pdf")
                    .objectKey("users/1001/notes/2001/assets/uuid-quota-legacy_500m.pdf")
                    .source(Asset.AssetSource.upload)
                    .status(AssetStatus.PENDING)
                    .purpose(AssetPurpose.NOTE_ASSET)
                    .uploadExpiresAt(LocalDateTime.now().minusMinutes(25))
                    .build();
            legacyIntentExpired.claimPromotionIntent(
                    "users/1001/notes/2001/confirmed/uuid-quota-legacy-abc.pdf",
                    "users/1001/notes/2001/assets/uuid-quota-legacy_500m.pdf",
                    11L,
                    null,
                    null);
            legacyIntentExpired = assetRepository.saveAndFlush(legacyIntentExpired);

            assertThatThrownBy(() -> assetsService.generateUploadUrl(ALICE, new UploadUrlRequest(
                    ALICE_NOTE, "overflow-legacy-15m.pdf", "application/pdf", 15L * 1024 * 1024, AssetPurpose.NOTE_ASSET)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.STORAGE4005);
            assertThat(assetRepository.findById(legacyIntentExpired.getId())).isPresent();
        } finally {
            if (newlyIssuedId != null) {
                assetRepository.findById(newlyIssuedId).ifPresent(a -> assetRepository.deleteById(a.getId()));
            }
            assetRepository.findById(activeLeaseExpired.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            if (legacyIntentExpired != null) {
                assetRepository.findById(legacyIntentExpired.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            }
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-quota%");
        }
    }

    @Test
    void subscriptionOnDemandAndMaintenanceBatchStayConsistentWithLazyDailyCreditReset() {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
        User alice = userRepository.findById(ALICE).orElseThrow();
        User bob = userRepository.findById(BOB).orElseThrow();

        // 기존 활성 플랜/크레딧 정리 후 테스트 상태 구성
        jdbcTemplate.update("DELETE FROM user_plans WHERE user_id IN (?, ?)", ALICE, BOB);
        jdbcTemplate.update("DELETE FROM credit_history WHERE user_id IN (?, ?)", ALICE, BOB);
        jdbcTemplate.update("DELETE FROM credit_balance WHERE user_id IN (?, ?)", ALICE, BOB);

        // ALICE: 자동 갱신 만기 도래 STANDARD 플랜 (배치 실행 전에 사용자가 먼저 조회)
        userPlanRepository.saveAndFlush(UserPlan.builder()
                .user(alice)
                .planType(PlanType.STANDARD)
                .startedAt(now.minusMonths(1).minusHours(2))
                .expiredAt(now.minusHours(2))
                .isActive(true)
                .build());
        creditBalanceRepository.saveAndFlush(CreditBalance.builder()
                .user(alice)
                .dailyFreeCredit(0)
                .dailyFreeLimit(100)
                .dailyExpiresAt(now.minusHours(1))
                .freeCredit(0)
                .paidCredit(0)
                .build());

        // BOB: 만기 도래 예약 취소 PRO -> FREE 전환 + 만료 일일 크레딧 (미접속 사용자, 유지보수 Job이 수렴)
        userPlanRepository.saveAndFlush(UserPlan.builder()
                .user(bob)
                .planType(PlanType.PRO)
                .startedAt(now.minusMonths(1).minusHours(3))
                .expiredAt(now.minusHours(3))
                .canceledAt(now.minusDays(5))
                .nextPlanType(PlanType.FREE)
                .isActive(true)
                .build());
        creditBalanceRepository.saveAndFlush(CreditBalance.builder()
                .user(bob)
                .dailyFreeCredit(0)
                .dailyFreeLimit(100)
                .dailyExpiresAt(now.minusHours(1))
                .freeCredit(0)
                .paidCredit(0)
                .build());

        // 1) ALICE는 배치 실행 전 조회만으로도 자동 갱신 + 월간 크레딧 1회 지급 + 일일 크레딧 지연 초기화를 일관되게 확인한다
        var aliceSub = subscriptionService.getSubscription(ALICE);
        assertThat(aliceSub.currentPlan().name()).isEqualTo("standard");
        assertThat(aliceSub.period().daysRemaining()).isGreaterThan(0);
        UserPlan aliceActivePlan = userPlanRepository.findActiveByUserId(ALICE).orElseThrow();
        assertThat(aliceActivePlan.getExpiredAt()).isAfter(now);
        CreditBalance aliceBalanceAfterOnDemand = creditBalanceRepository.findByUserId(ALICE).orElseThrow();
        assertThat(aliceBalanceAfterOnDemand.getPaidCredit()).isEqualTo(PlanType.STANDARD.getMonthlyCreditLimit());
        assertThat(creditBalanceService.getBalanceSnapshot(ALICE).dailyFreeCredit()).isEqualTo(100);

        // 2) 유지보수 Job 실행: ALICE는 중복 지급 0건(멱등), BOB은 FREE 전환 + 일일 크레딧 안전 스윕 완료
        MaintenanceJobRunner.MaintenanceRunReport report = maintenanceJobRunner.executeMaintenancePass();
        assertThat(report.exitCode()).isZero();
        assertThat(report.planTransitionsProcessed()).isGreaterThanOrEqualTo(1);
        assertThat(report.dailyCreditsReset()).isGreaterThanOrEqualTo(1);

        CreditBalance aliceBalanceAfterJob = creditBalanceRepository.findByUserId(ALICE).orElseThrow();
        assertThat(aliceBalanceAfterJob.getPaidCredit()).isEqualTo(PlanType.STANDARD.getMonthlyCreditLimit());

        UserPlan bobActivePlan = userPlanRepository.findActiveByUserId(BOB).orElseThrow();
        assertThat(bobActivePlan.getPlanType()).isEqualTo(PlanType.FREE);

        CreditBalance bobBalanceAfterJob = creditBalanceRepository.findByUserId(BOB).orElseThrow();
        assertThat(bobBalanceAfterJob.getDailyFreeCredit()).isEqualTo(100);
        assertThat(bobBalanceAfterJob.getDailyExpiresAt()).isAfter(now);
    }

    private static byte[] createSimplePdf(int pages) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < pages; i++) {
                doc.addPage(new PDPage());
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Configuration
    static class StubGcsConfig {
        @Bean
        @Primary
        GcsService stubGcsService() {
            return mock(GcsService.class);
        }
    }
}
