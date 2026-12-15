package com.proovy.global.maintenance;

import static com.proovy.domain.run.brain.InternalRunContract.CONTRACT_VERSION;
import static com.proovy.domain.run.brain.InternalRunContract.SOURCE_CONTRACT_VERSION;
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

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.proovy.ProovyApiApplication;
import com.proovy.domain.asset.dto.request.UploadUrlRequest;
import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.entity.AssetThumbnailJob;
import com.proovy.domain.asset.entity.StorageCleanupOutbox;
import com.proovy.domain.asset.entity.StorageReconcileState;
import com.proovy.domain.asset.index.AssetIndexWorker;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.repository.AssetThumbnailJobRepository;
import com.proovy.domain.asset.repository.StorageCleanupOutboxRepository;
import com.proovy.domain.asset.repository.StorageReconcileStateRepository;
import com.proovy.domain.asset.service.AssetsService;
import com.proovy.domain.asset.service.PdfIsolationRunner;
import com.proovy.domain.asset.service.StorageCleanupOutboxService;
import com.proovy.domain.asset.service.TurnAttachmentStagingService;
import com.proovy.domain.conversation.repository.TurnAttachmentRepository;
import com.proovy.domain.credit.entity.CreditBalance;
import com.proovy.domain.credit.repository.CreditBalanceRepository;
import com.proovy.domain.credit.service.CreditBalanceService;
import com.proovy.domain.run.brain.CleanupOutcome;
import com.proovy.domain.run.brain.RunRecordState;
import com.proovy.domain.run.brain.RunStatusResponse;
import com.proovy.domain.run.brain.RuntimeCleanupRequest;
import com.proovy.domain.run.brain.RuntimeCleanupResponse;
import com.proovy.domain.run.brain.StoredTerminal;
import com.proovy.domain.run.brain.StoredTerminalType;
import com.proovy.domain.run.coordinator.RunCoordinator;
import com.proovy.domain.user.entity.PlanType;
import com.proovy.domain.user.entity.User;
import com.proovy.domain.user.entity.UserPlan;
import com.proovy.domain.user.repository.UserPlanRepository;
import com.proovy.domain.user.repository.UserRepository;
import com.proovy.domain.user.service.SubscriptionService;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.brain.BrainRunClient;
import com.proovy.global.infra.gcs.GcsService;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import com.proovy.global.response.ErrorCode;
import com.proovy.support.db.PostgresTestDatabase;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Callable;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.WebApplicationContext;
import reactor.core.publisher.Mono;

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
        classes = {ProovyApiApplication.class, MaintenanceJobPostgresTest.StubJobDependencies.class},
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
        db = PostgresTestDatabase.createEmpty();
        var flyway = Flyway.configure()
                .dataSource(db.jdbcUrl(), PostgresTestDatabase.adminUser(), PostgresTestDatabase.adminPassword())
                .locations("classpath:db/migration")
                .target("11")
                .load();
        flyway.migrate();
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("11");
        assertThat(db.flyway(PostgresTestDatabase.adminUser(), PostgresTestDatabase.adminPassword())
                .migrate().migrationsExecuted).isEqualTo(4);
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
    @MockitoSpyBean AssetRepository assetRepository;
    @MockitoSpyBean AssetThumbnailJobRepository thumbnailJobRepository;
    @MockitoSpyBean StorageCleanupOutboxRepository outboxRepository;
    @Autowired StorageReconcileStateRepository reconcileStateRepository;
    @Autowired StorageCleanupOutboxService storageCleanupOutboxService;
    @Autowired TurnAttachmentStagingService turnAttachmentStagingService;
    @Autowired TurnAttachmentRepository turnAttachmentRepository;
    @Autowired ThumbnailService thumbnailService;
    @Autowired SubscriptionService subscriptionService;
    @Autowired CreditBalanceService creditBalanceService;
    @Autowired RunDispatchReservationRetentionService reservationRetentionService;
    @Autowired UserRepository userRepository;
    @Autowired UserPlanRepository userPlanRepository;
    @Autowired CreditBalanceRepository creditBalanceRepository;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbcTemplate;
    @PersistenceContext EntityManager entityManager;
    @Autowired GcsService gcsService;
    @Autowired BrainRunClient brainRunClient;
    @Autowired AssetIndexWorker assetIndexWorker;

    @org.junit.jupiter.api.BeforeEach
    void resetJobStubs() {
        org.mockito.Mockito.reset(gcsService, brainRunClient);
        when(brainRunClient.cleanup(any())).thenReturn(Mono.empty());
        when(gcsService.listObjectsPage(anyString(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(new GcsService.ListedBlobPage(List.of(), null));
    }

    @Test
    void maintenanceJobContextBootsWithoutWebServerOrSchedulersAndRunsIdempotently() {
        assertThat(applicationContext).isNotInstanceOf(WebApplicationContext.class);
        assertThat(applicationContext.getBeansOfType(InProcessMaintenanceSchedulers.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(RunCoordinator.class)).isEmpty();
        assertThat(assetIndexWorker.isRunning()).isFalse();
        assertThat(assetIndexWorker.isBatchPollingActive()).isFalse();
        assertThat(assetIndexWorker.isRevokeRecoveryActive()).isFalse();

        assertThat(applicationContext.getEnvironment().getProperty("proovy.run.dispatch.mode"))
                .isEqualTo("local-poll");
        assertThat(jdbcTemplate.queryForList("""
                SELECT version FROM flyway_schema_history
                WHERE version IN ('11', '12', '12.1', '13', '14') AND success
                ORDER BY installed_rank
                """, String.class)).containsExactly("11", "12", "12.1", "13", "14");
        assertThat(maintenanceJobRunner.getExitCode()).isZero();
        MaintenanceJobRunner.MaintenanceRunReport firstReport = maintenanceJobRunner.getLastReport();
        assertThat(firstReport).isNotNull();
        assertThat(firstReport.exitCode()).isZero();
        assertThat(firstReport.failedSteps()).isEmpty();
        assertThat(firstReport.completedSteps()).containsExactly(
                "thumbnail-jobs",
                "run-runtime-cleanup",
                "asset-index-revokes",
                "asset-index-jobs",
                "storage-cleanup-and-reconcile",
                "ocr-timeout",
                "subscription-plan-transitions",
                "subscription-auto-renewals",
                "daily-credit-safety-sweep",
                "dispatch-reservation-retention");
        assertThat(firstReport.skippedSteps()).isEmpty();

        // 2회 재실행해도 멱등하게 Exit 0으로 완료된다
        MaintenanceJobRunner.MaintenanceRunReport secondReport = maintenanceJobRunner.executeMaintenancePass();
        assertThat(secondReport.exitCode()).isZero();
        assertThat(secondReport.failedSteps()).isEmpty();
    }

    @Test
    void noWebJobDrainsDueCleanupAndPreservesUnprovenAndFutureRows() {
        UUID terminalId = UUID.randomUUID();
        UUID retiredId = UUID.randomUUID();
        UUID futureId = UUID.randomUUID();
        String fence = "retired-job-fence";
        var terminalRequest = RuntimeCleanupRequest.of(terminalId.toString());
        var retiredRequest = RuntimeCleanupRequest.of(retiredId.toString());
        when(brainRunClient.cleanup(terminalRequest)).thenReturn(Mono.just(new RuntimeCleanupResponse(
                CONTRACT_VERSION, terminalId.toString(), CleanupOutcome.CLEANED, RunRecordState.ABSENT)));
        when(brainRunClient.status(any(), any())).thenReturn(Mono.just(new RunStatusResponse(
                CONTRACT_VERSION, retiredId.toString(), RunRecordState.ABSENT, null, null, null, null)));

        try {
            jdbcTemplate.update("INSERT INTO run_runtime_cleanup_outbox (run_id, available_at) VALUES (?, 'epoch')",
                    terminalId);
            jdbcTemplate.update("""
                    INSERT INTO run_runtime_cleanup_outbox
                        (run_id, source_terminal, request_deadline_at, attempt, fence_token, available_at)
                    VALUES (?, FALSE, 'epoch', 2, ?, 'epoch')
                    """, retiredId, fence);
            jdbcTemplate.update("""
                    INSERT INTO run_runtime_cleanup_outbox (run_id, available_at)
                    VALUES (?, clock_timestamp() + interval '1 hour')
                    """, futureId);

            var firstPass = maintenanceJobRunner.executeMaintenancePass();
            assertThat(firstPass.exitCode()).isZero();
            assertThat(firstPass.runtimeCleanupsCompleted()).isEqualTo(1);
            verify(brainRunClient, never()).cleanup(retiredRequest);
            assertThat(jdbcTemplate.queryForObject("""
                    SELECT last_error FROM run_runtime_cleanup_outbox WHERE run_id = ? AND completed_at IS NULL
                    """, String.class, retiredId)).isEqualTo("RETIRED_TERMINAL_UNPROVEN");

            var terminal = new StoredTerminal(SOURCE_CONTRACT_VERSION, retiredId.toString(), 2, fence,
                    "test-terminal", OffsetDateTime.now(), StoredTerminalType.RUN_FAILED,
                    JsonNodeFactory.instance.objectNode());
            when(brainRunClient.status(any(), any())).thenReturn(Mono.just(new RunStatusResponse(
                    CONTRACT_VERSION, retiredId.toString(), RunRecordState.TERMINAL, 2, fence, "a".repeat(64), terminal)));
            when(brainRunClient.cleanup(retiredRequest)).thenReturn(Mono.just(new RuntimeCleanupResponse(
                    CONTRACT_VERSION, retiredId.toString(), CleanupOutcome.NOOP, RunRecordState.ABSENT)));
            jdbcTemplate.update("UPDATE run_runtime_cleanup_outbox SET available_at = 'epoch' WHERE run_id = ?", retiredId);

            assertThat(maintenanceJobRunner.executeMaintenancePass().runtimeCleanupsCompleted()).isEqualTo(1);
            assertThat(maintenanceJobRunner.executeMaintenancePass().runtimeCleanupsCompleted()).isZero();
            assertThat(jdbcTemplate.queryForObject("""
                    SELECT completed_at IS NOT NULL AND retired_terminal_stored_at IS NOT NULL AND retired_terminal IS NULL
                    FROM run_runtime_cleanup_outbox WHERE run_id = ?
                    """, Boolean.class, retiredId)).isTrue();
            verify(brainRunClient).cleanup(terminalRequest);
            verify(brainRunClient).cleanup(retiredRequest);
            verify(brainRunClient, never()).cleanup(RuntimeCleanupRequest.of(futureId.toString()));
            verify(brainRunClient, never()).stream(any());
        } finally {
            jdbcTemplate.update("DELETE FROM run_runtime_cleanup_outbox WHERE run_id IN (?, ?, ?)",
                    terminalId, retiredId, futureId);
        }
    }

    @Test
    void maintenanceJobEnabledFalseDisablesBothRunnerAndExitCoordinator() {
        String dbUrl = db.jdbcUrl() + (db.jdbcUrl().contains("?") ? "&sslmode=disable" : "?sslmode=disable");
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(
                ProovyApiApplication.class, StubJobDependencies.class)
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
                        "--proovy.maintenance.job.enabled=false");
        try {
            assertThat(ctx).isNotInstanceOf(WebApplicationContext.class);
            assertThat(ctx.getBeansOfType(MaintenanceJobRunner.class)).isEmpty();
            assertThat(ctx.getBeansOfType(MaintenanceJobExitCoordinator.class)).isEmpty();
        } finally {
            SpringApplication.exit(ctx);
        }
    }

    @Test
    void standaloneProdMaintenanceJobProfileAutoClosesContextWithExitZeroWithoutWebServer() {
        String dbUrl = db.jdbcUrl() + (db.jdbcUrl().contains("?") ? "&sslmode=disable" : "?sslmode=disable");
        ConfigurableApplicationContext jobContext = new SpringApplicationBuilder(
                ProovyApiApplication.class, StubJobDependencies.class)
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
                ProovyApiApplication.class, StubJobDependencies.class)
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

        try (var renderer = org.mockito.Mockito.mockStatic(PdfIsolationRunner.class)) {
            renderer.when(() -> PdfIsolationRunner.renderPdfThumbnail(eq(pdfBytes), anyLong()))
                    .thenReturn(tinyImage("jpg"));
            MaintenanceJobRunner.MaintenanceRunReport report = maintenanceJobRunner.executeMaintenancePass();
            assertThat(report.exitCode()).isZero();
            assertThat(report.thumbnailJobsProcessed()).isGreaterThanOrEqualTo(1);
            renderer.verify(() -> PdfIsolationRunner.renderPdfThumbnail(eq(pdfBytes), anyLong()));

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

    @Test
    void delayedStaleThumbnailWorkerCannotOverrideWinnerAtIntentOrLinkAndCleansOwnAttemptOnly() throws Exception {
        byte[] pdfBytes = createSimplePdf(1);
        String confirmedKey1 = "users/1001/notes/2001/confirmed/uuid-stale-thumb-1_doc.pdf";
        String confirmedKey2 = "users/1001/notes/2001/confirmed/uuid-stale-thumb-2_doc.pdf";

        Asset pdf1 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("stale1.pdf").fileSize((long) pdfBytes.length)
                .mimeType("application/pdf").objectKey(confirmedKey1)
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());
        Asset pdf2 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("stale2.pdf").fileSize((long) pdfBytes.length)
                .mimeType("application/pdf").objectKey(confirmedKey2)
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());

        when(gcsService.readFileBytesBounded(eq(confirmedKey1), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(pdfBytes);
        when(gcsService.readFileBytesBounded(eq(confirmedKey2), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(pdfBytes);

        try {
            // === Interleaving 1: 워커 A 선점 후 intent 기록 직전 멈춤 -> lease 만료 -> 워커 B 완료 -> A 재개 ===
            thumbnailService.enqueuePdfThumbnailJobInCurrentTx(pdf1.getId());
            ThumbnailService.ClaimedThumbnailJob claimA1 = thumbnailService.claimThumbnailJobByAssetId(pdf1.getId());
            assertThat(claimA1).isNotNull();
            assertThat(claimA1.generation()).isEqualTo(1);

            // A의 lease 만료 -> B 선점·렌더·연결·SUCCEEDED 확정
            jdbcTemplate.update(
                    "UPDATE asset_thumbnail_jobs SET claimed_until = ? WHERE id = ?",
                    Timestamp.valueOf(LocalDateTime.now().minusSeconds(5)),
                    claimA1.jobId());
            assertThat(thumbnailService.executeDurableThumbnailJob(claimA1.jobId())).isTrue();

            Asset winner1 = assetRepository.findById(pdf1.getId()).orElseThrow();
            String winner1Key = winner1.getThumbnailObjectKey();
            assertThat(winner1Key).isNotNull().endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX);
            AssetThumbnailJob winner1Job = thumbnailJobRepository.findById(claimA1.jobId()).orElseThrow();
            assertThat(winner1Job.getStatus()).isEqualTo(AssetThumbnailJob.Status.SUCCEEDED);
            assertThat(winner1Job.getGeneration()).isEqualTo(2);

            // 지연된 A가 intent 기록 시도 -> token/generation 펜스에 의해 ASSET4091 차단 (자산·outbox·작업 행 무변경)
            String staleIntentKey = ThumbnailService.generateTrackedThumbnailS3Key(confirmedKey1, "aaaa1111");
            assertThatThrownBy(() -> thumbnailService.claimAsyncThumbnailSafetyHandle(pdf1.getId(), staleIntentKey, claimA1))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);

            // 지연된 A가 전체 파이프라인 재개 시에도 승자 B의 썸네일·outbox·SUCCEEDED 상태를 절대 건드리지 않는다
            thumbnailService.executeClaimedThumbnailJob(claimA1);
            Asset afterStale1 = assetRepository.findById(pdf1.getId()).orElseThrow();
            assertThat(afterStale1.getThumbnailObjectKey()).isEqualTo(winner1Key);
            assertThat(afterStale1.getPendingThumbnailObjectKey()).isNull();
            assertThat(outboxRepository.findAll()).extracting("objectKey").doesNotContain(winner1Key, staleIntentKey);
            AssetThumbnailJob afterStale1Job = thumbnailJobRepository.findById(claimA1.jobId()).orElseThrow();
            assertThat(afterStale1Job.getStatus()).isEqualTo(AssetThumbnailJob.Status.SUCCEEDED);
            assertThat(afterStale1Job.getGeneration()).isEqualTo(2);

            // === Interleaving 2: 워커 A가 intent·업로드까지 마친 뒤 링크 직전 멈춤 -> B 완료 -> A 링크 시도 ===
            thumbnailService.enqueuePdfThumbnailJobInCurrentTx(pdf2.getId());
            ThumbnailService.ClaimedThumbnailJob claimA2 = thumbnailService.claimThumbnailJobByAssetId(pdf2.getId());
            assertThat(claimA2).isNotNull();
            String attemptA2Key = ThumbnailService.generateTrackedThumbnailS3Key(confirmedKey2, "aaaa2222");
            var handleA2 = thumbnailService.claimAsyncThumbnailSafetyHandle(pdf2.getId(), attemptA2Key, claimA2);
            assertThat(handleA2).isNotNull();

            // A의 lease 만료 -> B 선점·렌더·연결·SUCCEEDED 확정
            jdbcTemplate.update(
                    "UPDATE asset_thumbnail_jobs SET claimed_until = ? WHERE id = ?",
                    Timestamp.valueOf(LocalDateTime.now().minusSeconds(5)),
                    claimA2.jobId());
            assertThat(thumbnailService.executeDurableThumbnailJob(claimA2.jobId())).isTrue();

            Asset winner2 = assetRepository.findById(pdf2.getId()).orElseThrow();
            String winner2Key = winner2.getThumbnailObjectKey();
            assertThat(winner2Key).isNotNull().isNotEqualTo(attemptA2Key);

            // A가 이미 GCS에 올려둔 attemptA2Key로 최종 링크를 시도해도 원자적 lease/generation 펜스로 차단된다
            assertThatThrownBy(() -> thumbnailService.updateAssetThumbnail(
                    pdf2.getId(), attemptA2Key, handleA2.primaryOutboxId(), handleA2.followUpOutboxId(), claimA2))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);

            // 승자 B의 썸네일과 SUCCEEDED 작업은 보존되고, A의 in-flight 시도 키(attemptA2Key)만 안전망 outbox로 수거된다
            Asset afterStale2 = assetRepository.findById(pdf2.getId()).orElseThrow();
            assertThat(afterStale2.getThumbnailObjectKey()).isEqualTo(winner2Key);
            assertThat(outboxRepository.findAll()).extracting("objectKey")
                    .contains(attemptA2Key)
                    .doesNotContain(winner2Key);

            jdbcTemplate.update(
                    "UPDATE storage_cleanup_outbox SET not_before = ? WHERE object_key = ?",
                    Timestamp.valueOf(LocalDateTime.now().minusSeconds(5)),
                    attemptA2Key);
            storageCleanupOutboxService.processDueOutboxItems();

            verify(gcsService, times(2)).deleteFile(attemptA2Key);
            verify(gcsService, never()).deleteFile(winner2Key);
            assertThat(thumbnailJobRepository.findById(claimA2.jobId()).orElseThrow().getStatus())
                    .isEqualTo(AssetThumbnailJob.Status.SUCCEEDED);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-stale-thumb%");
            assetRepository.findById(pdf1.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            assetRepository.findById(pdf2.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void overlappingReconcileWorkersEnforceExclusiveLeaseAndCasCursorWithoutRegression() {
        jdbcTemplate.update("DELETE FROM storage_reconcile_state");
        int pageSize = 200;

        // 1) 배타적 lease 보유 중에는 중복 워커가 목록 조회·커서 덮어쓰기 없이 즉시 건너뛴다
        GcsService overlapGcs = mock(GcsService.class);
        StorageCleanupOutboxService workerA = new StorageCleanupOutboxService(
                outboxRepository, assetRepository, turnAttachmentRepository,
                reconcileStateRepository, overlapGcs, transactionManager);
        StorageCleanupOutboxService workerB = new StorageCleanupOutboxService(
                outboxRepository, assetRepository, turnAttachmentRepository,
                reconcileStateRepository, overlapGcs, transactionManager);

        LocalDateTime now = LocalDateTime.now();
        reconcileStateRepository.saveAndFlush(new StorageReconcileState(
                "orphan_storage_reconciler", "users/", "tok-page-2", 5L,
                "active-other-worker", now.plusMinutes(2), now, null, now));

        StorageCleanupOutboxService.ReconcileResult skipped = workerB.reconcileOrphanStorageObjects(2, 5_000L);
        assertThat(skipped.leaseAcquired()).isFalse();
        assertThat(skipped.pagesScanned()).isZero();
        verify(overlapGcs, never()).listObjectsPage(anyString(), any(), any(Integer.class));

        // 2) A가 page-2를 읽는 도중 lease가 만료되어 B가 page-4(cursor_version=7)까지 전진시킨 상황:
        //    지연된 A가 page-3을 저장하려 할 때 CAS(expectedVersion=5)가 0건을 갱신하므로 page-4 커서가 역행하지 않는다
        reconcileStateRepository.saveAndFlush(new StorageReconcileState(
                "orphan_storage_reconciler", "users/", "tok-page-2", 5L,
                null, null, now, null, now));

        when(overlapGcs.listObjectsPage("users/", "tok-page-2", pageSize)).thenAnswer(inv -> {
            // A가 GCS list 응답을 기다리는 사이 lease가 만료되고 B가 커서를 tok-page-4 (version=7)로 전진시킨다
            LocalDateTime raceNow = LocalDateTime.now();
            reconcileStateRepository.saveAndFlush(new StorageReconcileState(
                    "orphan_storage_reconciler", "users/", "tok-page-4", 7L,
                    "worker-b-lease", raceNow.plusMinutes(2), raceNow, null, raceNow));
            return new GcsService.ListedBlobPage(List.of(), "tok-page-3");
        });

        StorageCleanupOutboxService.ReconcileResult staleA = workerA.reconcileOrphanStorageObjects(2, 5_000L);
        assertThat(staleA.leaseAcquired()).isTrue();
        assertThat(staleA.deferred()).isTrue();

        StorageReconcileState stateAfterRace = reconcileStateRepository
                .findById("orphan_storage_reconciler").orElseThrow();
        assertThat(stateAfterRace.getPageToken()).isEqualTo("tok-page-4");
        assertThat(stateAfterRace.getCursorVersion()).isEqualTo(7L);
        assertThat(stateAfterRace.getLeaseToken()).isEqualTo("worker-b-lease");

        // 테스트 정리
        jdbcTemplate.update("DELETE FROM storage_reconcile_state");
    }

    @Test
    void transientListFailurePreservesCursorAndFailsJobWhileInvalidTokenResetsCursor() {
        jdbcTemplate.update("DELETE FROM storage_reconcile_state");
        jdbcTemplate.update("""
                INSERT INTO storage_reconcile_state (
                    reconciler_name, prefix, page_token, cursor_version, updated_at
                ) VALUES ('orphan_storage_reconciler', 'users/', 'tok-keep-me', 2, ?)
                """, Timestamp.valueOf(LocalDateTime.now()));

        int pageSize = 200;
        String recoveredOrphan = "users/1001/notes/2001/confirmed/uuid-invalid-tok-rec_a.png";
        when(gcsService.listObjectsPage("users/", "tok-keep-me", pageSize))
                .thenThrow(new BusinessException(ErrorCode.COMMON500))
                .thenThrow(new GcsService.InvalidPageTokenException("400 invalid pageToken", null));
        when(gcsService.listObjectsPage("users/", null, pageSize))
                .thenReturn(new GcsService.ListedBlobPage(
                        List.of(new GcsService.ListedBlob(recoveredOrphan, 2101L, Instant.now())), null));

        try {
            // 1) 일시적 GCS 오류(COMMON500): 커서(tok-keep-me)는 보존되고 MaintenanceJobRunner는 Exit 1을 보고한다
            MaintenanceJobRunner.MaintenanceRunReport failedReport = maintenanceJobRunner.executeMaintenancePass();
            assertThat(failedReport.exitCode()).isEqualTo(1);
            assertThat(failedReport.failedSteps()).containsExactly("storage-cleanup-and-reconcile");
            assertThat(reconcileStateRepository.findById("orphan_storage_reconciler").orElseThrow().getPageToken())
                    .isEqualTo("tok-keep-me");

            // 2) 확정된 무효 토큰(InvalidPageTokenException): 커서만 null로 초기화하고 Exit 0으로 복구 가능 종료
            MaintenanceJobRunner.MaintenanceRunReport resetReport = maintenanceJobRunner.executeMaintenancePass();
            assertThat(resetReport.exitCode()).isZero();
            assertThat(reconcileStateRepository.findById("orphan_storage_reconciler").orElseThrow().getPageToken())
                    .isNull();

            // 3) 다음 실행에서 첫 페이지부터 재스캔해 고아 객체를 generationMatch로 수거한다
            MaintenanceJobRunner.MaintenanceRunReport sweepReport = maintenanceJobRunner.executeMaintenancePass();
            assertThat(sweepReport.exitCode()).isZero();
            verify(gcsService).deleteFile(recoveredOrphan, 2101L);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_reconcile_state");
        }
    }

    @Test
    void missingGenerationOrphanBlobIsSkippedFailClosedWithoutUnconditionalDelete() {
        jdbcTemplate.update("DELETE FROM storage_reconcile_state");
        int pageSize = 200;
        String noGenKey = "users/1001/notes/2001/confirmed/uuid-nogen-skip_a.png";
        String withGenKey = "users/1001/notes/2001/confirmed/uuid-withgen-del_a.png";

        GcsService genGcs = mock(GcsService.class);
        when(genGcs.listObjectsPage("users/", null, pageSize))
                .thenReturn(new GcsService.ListedBlobPage(List.of(
                        new GcsService.ListedBlob(noGenKey, null, Instant.now()),
                        new GcsService.ListedBlob(withGenKey, 3102L, Instant.now())), null));

        StorageCleanupOutboxService svc = new StorageCleanupOutboxService(
                outboxRepository, assetRepository, turnAttachmentRepository,
                reconcileStateRepository, genGcs, transactionManager);

        StorageCleanupOutboxService.ReconcileResult res = svc.reconcileOrphanStorageObjects(2, 5_000L);
        assertThat(res.orphansDeleted()).isEqualTo(1);
        assertThat(res.missingGenerationSkipped()).isEqualTo(1);
        verify(genGcs).deleteFile(withGenKey, 3102L);
        verify(genGcs, never()).deleteFile(noGenKey);
        verify(genGcs, never()).deleteFile(noGenKey, null);
    }

    @Test
    void crashOnlyThumbnailClaimsExhaustMaxAttemptsAndSupportExplicitReplay() throws Exception {
        byte[] pdfBytes = createSimplePdf(1);
        String confirmedKey = "users/1001/notes/2001/confirmed/uuid-crash-cap_doc.pdf";
        Asset pdf = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("crash-cap.pdf").fileSize((long) pdfBytes.length)
                .mimeType("application/pdf").objectKey(confirmedKey)
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());

        when(gcsService.readFileBytesBounded(eq(confirmedKey), anyLong(), eq(ErrorCode.ASSET4002)))
                .thenReturn(pdfBytes);

        try {
            jdbcTemplate.update("""
                    INSERT INTO asset_thumbnail_jobs (
                        asset_id, status, generation, attempts, max_attempts, next_attempt_at
                    ) VALUES (?, 'PENDING', 0, 0, 2, ?)
                    """, pdf.getId(), Timestamp.valueOf(LocalDateTime.now().minusSeconds(5)));

            // 1차 선점 후 recordFailure 없이 즉시 크래시 -> attempts=1, gen=1 소비
            var c1 = thumbnailService.claimThumbnailJobByAssetId(pdf.getId());
            assertThat(c1).isNotNull();
            assertThat(c1.attempts()).isEqualTo(1);
            assertThat(c1.generation()).isEqualTo(1);
            jdbcTemplate.update("UPDATE asset_thumbnail_jobs SET claimed_until = ? WHERE id = ?",
                    Timestamp.valueOf(LocalDateTime.now().minusSeconds(5)), c1.jobId());

            // 2차 선점 후 또 크래시 -> attempts=2(=max_attempts), gen=2 소비
            var c2 = thumbnailService.claimThumbnailJobByAssetId(pdf.getId());
            assertThat(c2).isNotNull();
            assertThat(c2.attempts()).isEqualTo(2);
            assertThat(c2.generation()).isEqualTo(2);
            jdbcTemplate.update("UPDATE asset_thumbnail_jobs SET claimed_until = ? WHERE id = ?",
                    Timestamp.valueOf(LocalDateTime.now().minusSeconds(5)), c2.jobId());

            // 3차 스윕: max_attempts 소진된 만료 RUNNING 행은 재선점되지 않고 FAILED로 확정된다
            ThumbnailService.ThumbnailBatchResult res = thumbnailService.processDueThumbnailJobsBounded(5, 5_000L);
            assertThat(res.exhaustedMarkedFailed()).isGreaterThanOrEqualTo(1);
            AssetThumbnailJob failedJob = thumbnailJobRepository.findByAssetId(pdf.getId()).orElseThrow();
            assertThat(failedJob.getStatus()).isEqualTo(AssetThumbnailJob.Status.FAILED);
            assertThat(failedJob.getAttempts()).isEqualTo(2);
            assertThat(failedJob.getGeneration()).isEqualTo(2);

            // 명시적 복구 replay: attempts를 초기화하되 generation(>=2)은 단조 유지해 정상 복구 가능
            assertThat(thumbnailService.replayFailedThumbnailJob(pdf.getId())).isTrue();
            ThumbnailService.ThumbnailBatchResult recoveredRes = thumbnailService.processDueThumbnailJobsBounded(5, 10_000L);
            assertThat(recoveredRes.processed()).isGreaterThanOrEqualTo(1);

            AssetThumbnailJob succeededJob = thumbnailJobRepository.findByAssetId(pdf.getId()).orElseThrow();
            assertThat(succeededJob.getStatus()).isEqualTo(AssetThumbnailJob.Status.SUCCEEDED);
            assertThat(succeededJob.getGeneration()).isEqualTo(3);
            assertThat(assetRepository.findById(pdf.getId()).orElseThrow().getThumbnailObjectKey())
                    .isNotNull().endsWith(ThumbnailService.TRACKED_THUMBNAIL_SUFFIX);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-crash-cap%");
            assetRepository.findById(pdf.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void realStorageCleanupAndOcrTimeoutStagesStopAtDeadlineAndReportDeferredWork() throws Exception {
        Asset ocr1 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("ocr-t1.pdf").fileSize(128L)
                .mimeType("application/pdf").objectKey("users/1001/notes/2001/confirmed/uuid-ocr-t1.pdf")
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());
        Asset ocr2 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("ocr-t2.pdf").fileSize(128L)
                .mimeType("application/pdf").objectKey("users/1001/notes/2001/confirmed/uuid-ocr-t2.pdf")
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());
        Asset ocr3 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("ocr-t3.pdf").fileSize(128L)
                .mimeType("application/pdf").objectKey("users/1001/notes/2001/confirmed/uuid-ocr-t3.pdf")
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());

        Timestamp twoHoursAgo = Timestamp.valueOf(LocalDateTime.now().minusHours(2));
        jdbcTemplate.update(
                "UPDATE assets SET ocr_status = 'processing', updated_at = ? WHERE id IN (?, ?, ?)",
                twoHoursAgo, ocr1.getId(), ocr2.getId(), ocr3.getId());

        Asset exp1 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("exp-b1.png").fileSize(64L)
                .mimeType("image/png").objectKey("users/1001/notes/2001/assets/uuid-exp-b1.png")
                .source(Asset.AssetSource.upload).status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().minusMinutes(30)).build());
        Asset exp2 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("exp-b2.png").fileSize(64L)
                .mimeType("image/png").objectKey("users/1001/notes/2001/assets/uuid-exp-b2.png")
                .source(Asset.AssetSource.upload).status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().minusMinutes(30)).build());

        try {
            AtomicLong ocrClock = new AtomicLong();
            long budgetMs = 1_000L;
            long budgetNanos = TimeUnit.MILLISECONDS.toNanos(budgetMs);

            // Expire before the stage can start a transaction.
            var alreadyExpired = assetsService.markTimedOutOcrAsFailed(2, budgetMs,
                    () -> ocrClock.getAndSet(budgetNanos));
            assertThat(alreadyExpired)
                    .isEqualTo(new AssetsService.BoundedMaintenanceResult(0, true));

            // Expire after the write flushes. The current row must roll back.
            org.mockito.Mockito.doAnswer(invocation -> {
                Asset saved = entityManager.merge(invocation.<Asset>getArgument(0));
                entityManager.flush();
                ocrClock.addAndGet(budgetNanos);
                return saved;
            }).when(assetRepository).saveAndFlush(org.mockito.ArgumentMatchers.argThat(
                    (Asset candidate) -> candidate != null && ocr1.getId().equals(candidate.getId())));
            var rolledBack = assetsService.markTimedOutOcrAsFailed(2, budgetMs, ocrClock::get);
            assertThat(rolledBack).isEqualTo(new AssetsService.BoundedMaintenanceResult(0, true));
            assertThat(assetRepository.findById(ocr1.getId()).orElseThrow().getOcrStatus())
                    .isEqualTo(Asset.OcrStatus.processing);

            // Advancing the clock at commit keeps the first update and defers the second.
            org.mockito.Mockito.doAnswer(invocation -> {
                Asset saved = entityManager.merge(invocation.<Asset>getArgument(0));
                entityManager.flush();
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        ocrClock.addAndGet(budgetNanos);
                    }
                });
                return saved;
            }).when(assetRepository).saveAndFlush(org.mockito.ArgumentMatchers.argThat(
                    (Asset candidate) -> candidate != null && ocr1.getId().equals(candidate.getId())));
            var oneCommitted = assetsService.markTimedOutOcrAsFailed(2, budgetMs, ocrClock::get);
            assertThat(oneCommitted).isEqualTo(new AssetsService.BoundedMaintenanceResult(1, true));
            assertThat(assetRepository.findById(ocr1.getId()).orElseThrow().getOcrStatus())
                    .isEqualTo(Asset.OcrStatus.failed);
            assertThat(assetRepository.findById(ocr2.getId()).orElseThrow().getOcrStatus())
                    .isEqualTo(Asset.OcrStatus.processing);

            // A DB failure has a different outcome, even when it also aborts the row transaction.
            jdbcTemplate.execute("""
                    ALTER TABLE assets ADD CONSTRAINT test_reject_ocr_failure
                    CHECK (ocr_status <> 'failed' OR id <> %d)
                    """.formatted(ocr2.getId()));
            try {
                assertThatThrownBy(() -> assetsService.markTimedOutOcrAsFailed(2, budgetMs, ocrClock::get))
                        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            } finally {
                jdbcTemplate.execute("ALTER TABLE assets DROP CONSTRAINT test_reject_ocr_failure");
            }

            var executor = Executors.newSingleThreadExecutor();
            try (var connection = db.connect(); var lock = connection.createStatement()) {
                connection.setAutoCommit(false);
                lock.execute("SELECT id FROM assets WHERE id = " + ocr2.getId() + " FOR UPDATE");
                var blocked = executor.submit(() -> assetsService.markTimedOutOcrAsFailed(2, 1_000L, System::nanoTime));
                awaitBlockedStatement("update assets");
                assertThat(blocked.get(2, TimeUnit.SECONDS))
                        .isEqualTo(new AssetsService.BoundedMaintenanceResult(0, true));
                connection.rollback();
                assertThat(assetRepository.findById(ocr2.getId()).orElseThrow().getOcrStatus())
                        .isEqualTo(Asset.OcrStatus.processing);
            } finally {
                executor.shutdownNow();
            }

            // 2) 스토리지 정리 실제 스테이지: batchSize=1로 1건만 처리하고 잔여 행(exp2)은 deferred 보고
            AssetsService.BoundedMaintenanceResult storageRes = assetsService.cleanupFailedUploadAssetsBounded(
                    1, 1, 5_000L, System::nanoTime);
            assertThat(storageRes.deferred()).isTrue();
            assertThat(assetRepository.findById(exp1.getId())).isEmpty();
            assertThat(assetRepository.findById(exp2.getId())).isPresent();
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-exp-b%");
            for (Long id : List.of(ocr1.getId(), ocr2.getId(), ocr3.getId(), exp1.getId(), exp2.getId())) {
                assetRepository.findById(id).ifPresent(a -> assetRepository.deleteById(a.getId()));
            }
        }
    }

    @Test
    void boundedV12ReservationRetentionPrunesEligibleRowsOnlyAndHonorsBatchCap() {
        Instant now = Instant.now();
        Timestamp old48h = Timestamp.from(now.minus(Duration.ofHours(48)));
        Timestamp recent1h = Timestamp.from(now.minus(Duration.ofHours(1)));

        UUID activeRunId = UUID.randomUUID();
        UUID recentCompletedRunId = UUID.randomUUID();
        UUID oldCompletedRunId = UUID.randomUUID();
        UUID oldCanceledRunId = UUID.randomUUID();

        UUID openResId = UUID.randomUUID();
        UUID recentClosedResId = UUID.randomUUID();
        UUID oldClosed1 = UUID.randomUUID();
        UUID oldClosed2 = UUID.randomUUID();
        UUID oldClosed3 = UUID.randomUUID();
        UUID activeCommittedResId = UUID.randomUUID();
        UUID recentCompletedCommittedResId = UUID.randomUUID();
        UUID oldCompletedCommittedResId = UUID.randomUUID();
        UUID oldCanceledCommittedResId = UUID.randomUUID();
        UUID oldClosedForRunner = UUID.randomUUID();

        java.util.List<UUID> createdMsgIds = new java.util.ArrayList<>();
        try {
            insertAiRunRow(activeRunId, "RUNNING", old48h, null, createdMsgIds);
            insertAiRunRow(recentCompletedRunId, "COMPLETED", old48h, recent1h, createdMsgIds);
            insertAiRunRow(oldCompletedRunId, "COMPLETED", old48h, old48h, createdMsgIds);
            insertAiRunRow(oldCanceledRunId, "CANCELED", old48h, old48h, createdMsgIds);

            // 보존 대상 4건: OPEN(만료됐더라도 절대 미삭제), 최근 CLOSED, 활성 RUNNING의 COMMITTED, 최근 종결 COMMITTED
            insertReservationRow(openResId, "ADMIT_RUN", "k-open", activeRunId, "OPEN", old48h, old48h);
            insertReservationRow(recentClosedResId, "ADMIT_RUN", "k-closed-recent", UUID.randomUUID(), "CLOSED", recent1h, recent1h);
            insertReservationRow(activeCommittedResId, "ADMIT_RUN", "k-comm-active", activeRunId, "COMMITTED", old48h, old48h);
            insertReservationRow(recentCompletedCommittedResId, "ADMIT_RUN", "k-comm-recent", recentCompletedRunId, "COMMITTED", old48h, old48h);

            // 삭제 적격 5건: 오래된 CLOSED 3건 + 오래된 terminal(COMPLETED/CANCELED) COMMITTED 2건
            insertReservationRow(oldClosed1, "ADMIT_RUN", "k-closed-old-1", UUID.randomUUID(), "CLOSED", old48h, old48h);
            insertReservationRow(oldClosed2, "ADMIT_RUN", "k-closed-old-2", UUID.randomUUID(), "CLOSED", old48h, old48h);
            insertReservationRow(oldClosed3, "CANCEL_RUN", "k-closed-old-3", UUID.randomUUID(), "CLOSED", old48h, old48h);
            insertReservationRow(oldCompletedCommittedResId, "ADMIT_RUN", "k-comm-old-done", oldCompletedRunId, "COMMITTED", old48h, old48h);
            insertReservationRow(oldCanceledCommittedResId, "CANCEL_RUN", "k-comm-old-cancel", oldCanceledRunId, "COMMITTED", old48h, old48h);

            // 1차 bounded 실행(batchSize=2, maxBatches=1): 정확히 2건만 삭제하고 deferred=true 보고
            var pass1 = reservationRetentionService.pruneExpiredReservations(
                    Duration.ofHours(24), Duration.ofHours(24), 2, 1, 5_000L);
            assertThat(pass1.tablePresent()).isTrue();
            assertThat(pass1.deleted()).isEqualTo(2);
            assertThat(pass1.deferred()).isTrue();

            // 2차 실행: 나머지 적격 3건 삭제 완료(deferred=false), 보호 대상 4건은 전부 유지
            var pass2 = reservationRetentionService.pruneExpiredReservations(
                    Duration.ofHours(24), Duration.ofHours(24), 10, 5, 5_000L);
            assertThat(pass2.deleted()).isEqualTo(3);
            assertThat(pass2.deferred()).isFalse();

            List<UUID> remaining = jdbcTemplate.queryForList(
                    "SELECT reservation_id FROM run_dispatch_reservations", UUID.class);
            assertThat(remaining).containsExactlyInAnyOrder(
                    openResId, recentClosedResId, activeCommittedResId, recentCompletedCommittedResId);

            // 3차 검증: V12 테이블이 존재할 때 MaintenanceJobRunner는 해당 단계를 skipped가 아닌 completedSteps에 기록한다
            insertReservationRow(oldClosedForRunner, "ADMIT_RUN", "k-closed-runner", UUID.randomUUID(), "CLOSED", old48h, old48h);
            MaintenanceJobRunner.MaintenanceRunReport runnerReport = maintenanceJobRunner.executeMaintenancePass();
            assertThat(runnerReport.exitCode()).isZero();
            assertThat(runnerReport.completedSteps()).contains("dispatch-reservation-retention");
            assertThat(runnerReport.skippedSteps()).doesNotContain("dispatch-reservation-retention");
            assertThat(runnerReport.reservationsPruned()).isEqualTo(1);
        } finally {
            jdbcTemplate.update("""
                    DELETE FROM run_dispatch_reservations WHERE reservation_id IN (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, openResId, recentClosedResId, oldClosed1, oldClosed2, oldClosed3, activeCommittedResId,
                    recentCompletedCommittedResId, oldCompletedCommittedResId, oldCanceledCommittedResId, oldClosedForRunner);
            jdbcTemplate.update("DELETE FROM ai_runs WHERE run_id IN (?, ?, ?, ?)",
                    activeRunId, recentCompletedRunId, oldCompletedRunId, oldCanceledRunId);
            jdbcTemplate.update("DELETE FROM run_runtime_cleanup_outbox WHERE run_id IN (?, ?, ?, ?)",
                    activeRunId, recentCompletedRunId, oldCompletedRunId, oldCanceledRunId);
            for (UUID msgId : createdMsgIds) {
                jdbcTemplate.update("DELETE FROM chat_messages WHERE message_id = ?", msgId);
            }
        }
    }

    @Test
    void thumbnailIntentAndLinkRejectLeaseThatExpiresWhileWaitingForRowLock() throws Exception {
        byte[] pdfBytes = createSimplePdf(1);
        String confirmedKey1 = "users/1001/notes/2001/confirmed/uuid-lockwait-1_doc.pdf";
        String confirmedKey2 = "users/1001/notes/2001/confirmed/uuid-lockwait-2_doc.pdf";
        Asset pdf1 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("lockwait1.pdf").fileSize((long) pdfBytes.length)
                .mimeType("application/pdf").objectKey(confirmedKey1)
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());
        Asset pdf2 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("lockwait2.pdf").fileSize((long) pdfBytes.length)
                .mimeType("application/pdf").objectKey(confirmedKey2)
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());

        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            // 1) intent 기록 경로: 진입 시점에는 lease가 아직 유효하나 FOR UPDATE 대기 중 만료(소유자 미변경) -> ASSET4091 차단
            thumbnailService.enqueuePdfThumbnailJobInCurrentTx(pdf1.getId());
            ThumbnailService.ClaimedThumbnailJob claim1 = thumbnailService.claimThumbnailJobByAssetId(pdf1.getId());
            assertThat(claim1).isNotNull();
            AssetThumbnailJob j1 = thumbnailJobRepository.findById(claim1.jobId()).orElseThrow();
            org.springframework.test.util.ReflectionTestUtils.setField(
                    j1, "claimedUntil", LocalDateTime.now().plusNanos(TimeUnit.MILLISECONDS.toNanos(200L)));
            thumbnailJobRepository.saveAndFlush(j1);

            java.util.concurrent.CountDownLatch lock1Held = new java.util.concurrent.CountDownLatch(1);
            var blocker1 = executor.submit(() -> {
                var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tx.executeWithoutResult(status -> {
                    thumbnailJobRepository.findByIdForUpdate(claim1.jobId()).orElseThrow();
                    lock1Held.countDown();
                    try {
                        Thread.sleep(450L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                });
            });
            assertThat(lock1Held.await(5, TimeUnit.SECONDS)).isTrue();

            String attemptKey1 = ThumbnailService.generateTrackedThumbnailS3Key(confirmedKey1, "lw111111");
            assertThatThrownBy(() -> thumbnailService.claimAsyncThumbnailSafetyHandle(pdf1.getId(), attemptKey1, claim1))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);
            blocker1.get(5, TimeUnit.SECONDS);

            assertThat(assetRepository.findById(pdf1.getId()).orElseThrow().getPendingThumbnailObjectKey()).isNull();
            assertThat(outboxRepository.findAll()).extracting("objectKey").doesNotContain(attemptKey1);

            // 2) 최종 링크 경로: intent는 정상 획득 후, 링크 진입 시 lease 유효하나 FOR UPDATE 대기 중 만료 -> ASSET4091 차단
            thumbnailService.enqueuePdfThumbnailJobInCurrentTx(pdf2.getId());
            ThumbnailService.ClaimedThumbnailJob claim2 = thumbnailService.claimThumbnailJobByAssetId(pdf2.getId());
            assertThat(claim2).isNotNull();
            String attemptKey2 = ThumbnailService.generateTrackedThumbnailS3Key(confirmedKey2, "lw222222");
            var handle2 = thumbnailService.claimAsyncThumbnailSafetyHandle(pdf2.getId(), attemptKey2, claim2);
            assertThat(handle2).isNotNull();

            AssetThumbnailJob j2 = thumbnailJobRepository.findById(claim2.jobId()).orElseThrow();
            org.springframework.test.util.ReflectionTestUtils.setField(
                    j2, "claimedUntil", LocalDateTime.now().plusNanos(TimeUnit.MILLISECONDS.toNanos(200L)));
            thumbnailJobRepository.saveAndFlush(j2);

            java.util.concurrent.CountDownLatch lock2Held = new java.util.concurrent.CountDownLatch(1);
            var blocker2 = executor.submit(() -> {
                var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tx.executeWithoutResult(status -> {
                    thumbnailJobRepository.findByIdForUpdate(claim2.jobId()).orElseThrow();
                    lock2Held.countDown();
                    try {
                        Thread.sleep(450L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                });
            });
            assertThat(lock2Held.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> thumbnailService.updateAssetThumbnail(
                    pdf2.getId(), attemptKey2, handle2.primaryOutboxId(), handle2.followUpOutboxId(), claim2))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.ASSET4091);
            blocker2.get(5, TimeUnit.SECONDS);

            assertThat(assetRepository.findById(pdf2.getId()).orElseThrow().getThumbnailObjectKey()).isNull();
            assertThat(thumbnailJobRepository.findById(claim2.jobId()).orElseThrow().getStatus())
                    .isEqualTo(AssetThumbnailJob.Status.RUNNING);
        } finally {
            executor.shutdownNow();
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-lockwait%");
            assetRepository.findById(pdf1.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
            assetRepository.findById(pdf2.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void invalidTokenResetChecksCasOwnershipAndNullPageFailsClosedWithoutFallback() {
        jdbcTemplate.update("DELETE FROM storage_reconcile_state");
        int pageSize = 200;
        LocalDateTime now = LocalDateTime.now();

        try {
            // 1) listObjectsPage가 null을 반환하면 무제한 listObjects 폴백 없이 COMMON500 실패 전파 + 커서 보존
            reconcileStateRepository.saveAndFlush(new StorageReconcileState(
                    "orphan_storage_reconciler", "users/", "tok-keep-on-null", 3L,
                    null, null, now, null, now));
            when(gcsService.listObjectsPage("users/", "tok-keep-on-null", pageSize)).thenReturn(null);

            MaintenanceJobRunner.MaintenanceRunReport nullPageReport = maintenanceJobRunner.executeMaintenancePass();
            assertThat(nullPageReport.exitCode()).isEqualTo(1);
            assertThat(nullPageReport.failedSteps()).containsExactly("storage-cleanup-and-reconcile");
            assertThat(reconcileStateRepository.findById("orphan_storage_reconciler").orElseThrow().getPageToken())
                    .isEqualTo("tok-keep-on-null");
            verify(gcsService, never()).listObjects(anyString());

            // 1-b) pageToken이 null일 때도 null 응답은 listObjects 폴백 대신 실패 전파
            reconcileStateRepository.saveAndFlush(new StorageReconcileState(
                    "orphan_storage_reconciler", "users/", null, 4L,
                    null, null, now, null, now));
            when(gcsService.listObjectsPage("users/", null, pageSize)).thenReturn(null);
            assertThatThrownBy(() -> storageCleanupOutboxService.reconcileOrphanStorageObjects(2, 5_000L))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.COMMON500);
            verify(gcsService, never()).listObjects(anyString());

            // 2) InvalidPageTokenException 처리 중 이미 다른 워커가 lease/cursor를 교체했다면
            //    CAS reset은 0건을 갱신하고 cursorReset=false, deferred=true로 경합 이월만 보고한다
            reconcileStateRepository.saveAndFlush(new StorageReconcileState(
                    "orphan_storage_reconciler", "users/", "tok-race-invalid", 5L,
                    null, null, now, null, now));
            GcsService raceGcs = mock(GcsService.class);
            when(raceGcs.listObjectsPage("users/", "tok-race-invalid", pageSize)).thenAnswer(inv -> {
                LocalDateTime raceNow = LocalDateTime.now();
                reconcileStateRepository.saveAndFlush(new StorageReconcileState(
                        "orphan_storage_reconciler", "users/", "tok-winner-v9", 9L,
                        "winner-worker-lease", raceNow.plusMinutes(2), raceNow, null, raceNow));
                throw new GcsService.InvalidPageTokenException("400 invalid pageToken", null);
            });
            StorageCleanupOutboxService staleWorker = new StorageCleanupOutboxService(
                    outboxRepository, assetRepository, turnAttachmentRepository,
                    reconcileStateRepository, raceGcs, transactionManager);

            StorageCleanupOutboxService.ReconcileResult raceRes = staleWorker.reconcileOrphanStorageObjects(2, 5_000L);
            assertThat(raceRes.leaseAcquired()).isTrue();
            assertThat(raceRes.cursorReset()).isFalse();
            assertThat(raceRes.deferred()).isTrue();

            StorageReconcileState winnerState = reconcileStateRepository.findById("orphan_storage_reconciler").orElseThrow();
            assertThat(winnerState.getPageToken()).isEqualTo("tok-winner-v9");
            assertThat(winnerState.getCursorVersion()).isEqualTo(9L);
            assertThat(winnerState.getLeaseToken()).isEqualTo("winner-worker-lease");
        } finally {
            jdbcTemplate.update("DELETE FROM storage_reconcile_state");
        }
    }

    @Test
    void exhaustedThumbnailReapIsBoundedAndLastElementBudgetOverrunIsObserved() throws Exception {
        byte[] pdfBytes = createSimplePdf(1);
        Asset ex1 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("ex-reap-1.pdf").fileSize(64L)
                .mimeType("application/pdf").objectKey("users/1001/notes/2001/confirmed/uuid-ex-reap-1.pdf")
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());
        Asset ex2 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("ex-reap-2.pdf").fileSize(64L)
                .mimeType("application/pdf").objectKey("users/1001/notes/2001/confirmed/uuid-ex-reap-2.pdf")
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());
        Asset ex3 = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("ex-reap-3.pdf").fileSize(64L)
                .mimeType("application/pdf").objectKey("users/1001/notes/2001/confirmed/uuid-ex-reap-3.pdf")
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());

        String lastKey = "users/1001/notes/2001/confirmed/uuid-last-overrun_doc.pdf";
        Asset lastItem = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("last-overrun.pdf").fileSize((long) pdfBytes.length)
                .mimeType("application/pdf").objectKey(lastKey)
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());

        try {
            // 1) 만료·소진된 RUNNING 작업 3건에 대해 batchSize=2로 reap 실행 -> 정확히 2건만 FAILED, deferred=true
            Timestamp expired = Timestamp.valueOf(LocalDateTime.now().minusMinutes(5));
            for (Asset ex : List.of(ex1, ex2, ex3)) {
                jdbcTemplate.update("""
                        INSERT INTO asset_thumbnail_jobs (
                            asset_id, status, generation, attempts, max_attempts, next_attempt_at, claim_token, claimed_until
                        ) VALUES (?, 'RUNNING', 3, 3, 3, ?, ?, ?)
                        """, ex.getId(), expired, "tok-" + ex.getId(), expired);
            }

            ThumbnailService.ThumbnailBatchResult reap1 = thumbnailService.processDueThumbnailJobsBounded(2, 5_000L);
            assertThat(reap1.exhaustedMarkedFailed()).isEqualTo(2);
            assertThat(reap1.deferred()).isTrue();
            long failedAfterFirst = List.of(ex1.getId(), ex2.getId(), ex3.getId()).stream()
                    .map(id -> thumbnailJobRepository.findByAssetId(id).orElseThrow().getStatus())
                    .filter(s -> s == AssetThumbnailJob.Status.FAILED)
                    .count();
            assertThat(failedAfterFirst).isEqualTo(2);

            ThumbnailService.ThumbnailBatchResult reap2 = thumbnailService.processDueThumbnailJobsBounded(2, 5_000L);
            assertThat(reap2.exhaustedMarkedFailed()).isEqualTo(1);
            long failedAfterSecond = List.of(ex1.getId(), ex2.getId(), ex3.getId()).stream()
                    .map(id -> thumbnailJobRepository.findByAssetId(id).orElseThrow().getStatus())
                    .filter(s -> s == AssetThumbnailJob.Status.FAILED)
                    .count();
            assertThat(failedAfterSecond).isEqualTo(3);

            // 2) 배치의 마지막(유일한) 원소 실행 도중 시간 예산을 초과해도 deferred=true로 관측된다
            thumbnailService.enqueuePdfThumbnailJobInCurrentTx(lastItem.getId());
            AtomicLong overrunClock = new AtomicLong(1_000_000L);
            when(gcsService.readFileBytesBounded(eq(lastKey), anyLong(), eq(ErrorCode.ASSET4002)))
                    .thenAnswer(inv -> {
                        // 마지막 항목의 GCS 읽기 도중 예산(20ms)을 넘기도록 시계를 50ms 전진
                        overrunClock.addAndGet(TimeUnit.MILLISECONDS.toNanos(50L));
                        return pdfBytes;
                    });

            ThumbnailService.ThumbnailBatchResult lastOverrunRes = thumbnailService.processDueThumbnailJobsBounded(
                    5, 20L, overrunClock::get);
            assertThat(lastOverrunRes.processed()).isEqualTo(1);
            assertThat(lastOverrunRes.deferred()).isTrue();
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-last-overrun%");
            for (Long id : List.of(ex1.getId(), ex2.getId(), ex3.getId(), lastItem.getId())) {
                assetRepository.findById(id).ifPresent(a -> assetRepository.deleteById(a.getId()));
            }
        }
    }

    @Test
    void thumbnailClaimIntentAndLinkEnforceRemainingDbLockTimeoutWithout250msFloor() throws Exception {
        byte[] pdfBytes = createSimplePdf(1);
        String key = "users/1001/notes/2001/confirmed/uuid-locktimeout_doc.pdf";
        Asset pdf = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("locktimeout.pdf").fileSize((long) pdfBytes.length)
                .mimeType("application/pdf").objectKey(key)
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());

        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            thumbnailService.enqueuePdfThumbnailJobInCurrentTx(pdf.getId());
            AssetThumbnailJob seeded = thumbnailJobRepository.findByAssetId(pdf.getId()).orElseThrow();

            // 1) claimThumbnailJobById: 행 잠금이 1,200ms 점유 중일 때 100ms 예산은 250ms 하한 없이 즉시 PG timeout 실패
            java.util.concurrent.CountDownLatch claimLockHeld = new java.util.concurrent.CountDownLatch(1);
            var claimBlocker = executor.submit(() -> holdJobRowLock(seeded.getId(), claimLockHeld, 1_200L));
            assertThat(claimLockHeld.await(5, TimeUnit.SECONDS)).isTrue();

            long t1 = System.nanoTime();
            assertThatThrownBy(() -> thumbnailService.claimThumbnailJobById(seeded.getId(), 100L))
                    .satisfies(ex -> assertThat(hasPostgresTimeoutSqlState(ex)).isTrue());
            long elapsed1 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);
            assertThat(elapsed1).isLessThan(450L);
            claimBlocker.get(5, TimeUnit.SECONDS);

            // 정상 선점 후 intent·link 잠금 타임아웃 검증
            ThumbnailService.ClaimedThumbnailJob claimed = thumbnailService.claimThumbnailJobById(seeded.getId(), 5_000L);
            assertThat(claimed).isNotNull();

            // 2) claimAsyncThumbnailSafetyHandle: 행 잠금 점유 중 100ms 예산으로 즉시 PG timeout 실패
            java.util.concurrent.CountDownLatch intentLockHeld = new java.util.concurrent.CountDownLatch(1);
            var intentBlocker = executor.submit(() -> holdJobRowLock(seeded.getId(), intentLockHeld, 1_200L));
            assertThat(intentLockHeld.await(5, TimeUnit.SECONDS)).isTrue();

            String attemptKey = ThumbnailService.generateTrackedThumbnailS3Key(key, "lt111111");
            long t2 = System.nanoTime();
            assertThatThrownBy(() -> thumbnailService.claimAsyncThumbnailSafetyHandle(
                    pdf.getId(), attemptKey, claimed, 100L))
                    .satisfies(ex -> assertThat(hasPostgresTimeoutSqlState(ex)).isTrue());
            long elapsed2 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2);
            assertThat(elapsed2).isLessThan(450L);
            intentBlocker.get(5, TimeUnit.SECONDS);

            // 정상 intent 획득 후 link 잠금 타임아웃 검증
            var handle = thumbnailService.claimAsyncThumbnailSafetyHandle(pdf.getId(), attemptKey, claimed, 5_000L);
            assertThat(handle).isNotNull();

            // 3) updateAssetThumbnail: 행 잠금 점유 중 100ms 예산으로 즉시 PG timeout 실패
            java.util.concurrent.CountDownLatch linkLockHeld = new java.util.concurrent.CountDownLatch(1);
            var linkBlocker = executor.submit(() -> holdJobRowLock(seeded.getId(), linkLockHeld, 1_200L));
            assertThat(linkLockHeld.await(5, TimeUnit.SECONDS)).isTrue();

            long t3 = System.nanoTime();
            assertThatThrownBy(() -> thumbnailService.updateAssetThumbnail(
                    pdf.getId(), attemptKey, handle.primaryOutboxId(), handle.followUpOutboxId(), claimed, 100L))
                    .satisfies(ex -> assertThat(hasPostgresTimeoutSqlState(ex)).isTrue());
            long elapsed3 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t3);
            assertThat(elapsed3).isLessThan(450L);
            linkBlocker.get(5, TimeUnit.SECONDS);

            // 4) RunDispatchReservationRetentionService: 테이블 존재 조회 자체도 deadline 예산 내에서 검사됨
            AtomicLong expiredClock = new AtomicLong(1_000_000L);
            var expiredRes = reservationRetentionService.pruneExpiredReservations(
                    Duration.ofHours(24), Duration.ofHours(24), 10, 1, 10L,
                    () -> expiredClock.addAndGet(TimeUnit.MILLISECONDS.toNanos(50L)));
            assertThat(expiredRes.deferred()).isTrue();
            assertThat(expiredRes.deleted()).isZero();
        } finally {
            executor.shutdownNow();
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-locktimeout%");
            assetRepository.findById(pdf.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void multiLockThumbnailTransactionEnforcesCumulativeAbsoluteDeadlineAcrossNoteAndJobLocks() throws Exception {
        byte[] pdfBytes = createSimplePdf(1);
        String key = "users/1001/notes/2001/confirmed/uuid-cumul-lock_doc.pdf";
        Asset pdf = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("cumul-lock.pdf").fileSize((long) pdfBytes.length)
                .mimeType("application/pdf").objectKey(key)
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            thumbnailService.enqueuePdfThumbnailJobInCurrentTx(pdf.getId());
            ThumbnailService.ClaimedThumbnailJob claimed = thumbnailService.claimThumbnailJobByAssetId(pdf.getId());
            assertThat(claimed).isNotNull();
            String attemptKey = ThumbnailService.generateTrackedThumbnailS3Key(key, "cm111111");
            var handle = thumbnailService.claimAsyncThumbnailSafetyHandle(pdf.getId(), attemptKey, claimed);
            assertThat(handle).isNotNull();

            try (var noteConnection = db.connect();
                 var jobConnection = db.connect();
                 var noteLock = noteConnection.createStatement();
                 var jobLock = jobConnection.createStatement()) {
                noteConnection.setAutoCommit(false);
                jobConnection.setAutoCommit(false);
                noteLock.execute("SELECT note_id FROM notes WHERE note_id = " + ALICE_NOTE + " FOR UPDATE");
                jobLock.execute("SELECT id FROM asset_thumbnail_jobs WHERE id = " + claimed.jobId() + " FOR UPDATE");

                var result = pool.submit(() -> {
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500L);
                    thumbnailService.updateAssetThumbnail(
                            pdf.getId(), attemptKey, handle.primaryOutboxId(), handle.followUpOutboxId(),
                            claimed, deadline, System::nanoTime);
                    return null;
                });

                awaitBlockedStatement("from notes");
                Thread.sleep(1_300L);
                noteConnection.commit();
                awaitBlockedStatement("from asset_thumbnail_jobs");

                // Keep the Job lock held. A fresh 2,500 ms allowance at that lock would fail this check.
                assertThatThrownBy(() -> result.get(1_750, TimeUnit.MILLISECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .satisfies(ex -> assertThat(hasPostgresTimeoutSqlState(ex)).isTrue());
                jobConnection.rollback();
            }

            // 링크와 SUCCEEDED 모두 미커밋 상태 유지
            assertThat(assetRepository.findById(pdf.getId()).orElseThrow().getThumbnailObjectKey()).isNull();
            assertThat(thumbnailJobRepository.findById(claimed.jobId()).orElseThrow().getStatus())
                    .isEqualTo(AssetThumbnailJob.Status.RUNNING);
        } finally {
            pool.shutdownNow();
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-cumul-lock%");
            assetRepository.findById(pdf.getId()).ifPresent(a -> assetRepository.deleteById(a.getId()));
        }
    }

    @Test
    void expiredBudgetAfterThumbnailUploadFailurePreservesDurableOutboxAndLease() throws Exception {
        byte[] png = tinyImage("png");
        String key = "users/1001/notes/2001/confirmed/uuid-postexp_image.png";
        Asset image = assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("postexp.png").fileSize((long) png.length)
                .mimeType("image/png").objectKey(key)
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE).build());

        var executor = Executors.newSingleThreadExecutor();
        try (var lockConnection = db.connect(); var lock = lockConnection.createStatement()) {
            lockConnection.setAutoCommit(false);
            thumbnailService.enqueuePdfThumbnailJobInCurrentTx(image.getId());
            ThumbnailService.ClaimedThumbnailJob claimed = thumbnailService.claimThumbnailJobByAssetId(image.getId());
            assertThat(claimed).isNotNull();

            AtomicLong thumbClock = new AtomicLong();
            long thumbDeadline = TimeUnit.MILLISECONDS.toNanos(500L);
            var failedUpload = new java.util.concurrent.CountDownLatch(1);

            when(gcsService.readFileBytesBounded(eq(key), anyLong(), eq(ErrorCode.ASSET4002))).thenReturn(png);
            when(gcsService.uploadFile(anyString(), any(), anyLong(), eq("image/jpeg"))).thenAnswer(inv -> {
                lock.execute("SELECT id FROM asset_thumbnail_jobs WHERE id = " + claimed.jobId() + " FOR UPDATE");
                thumbClock.set(thumbDeadline);
                failedUpload.countDown();
                throw new BusinessException(ErrorCode.COMMON500);
            });

            var result = executor.submit(
                    () -> thumbnailService.executeClaimedThumbnailJob(claimed, thumbDeadline, thumbClock::get));
            assertThat(failedUpload.await(5, TimeUnit.SECONDS)).isTrue();
            // The stage must return while the Job row remains locked.
            result.get(1, TimeUnit.SECONDS);
            lockConnection.rollback();

            // 선행 커밋된 2단계 durable 안전망 outbox(primary/followUp)가 DB에 보존되어 있고 lease TTL도 유지
            long durableOutboxCount = outboxRepository.findAll().stream()
                    .filter(o -> o.getObjectKey() != null && o.getObjectKey().contains("uuid-postexp"))
                    .count();
            assertThat(durableOutboxCount).isEqualTo(2L);
            assertThat(assetRepository.findById(image.getId()).orElseThrow().getThumbnailObjectKey()).isNull();
            AssetThumbnailJob jobAfter = thumbnailJobRepository.findById(claimed.jobId()).orElseThrow();
            assertThat(jobAfter.getStatus()).isEqualTo(AssetThumbnailJob.Status.RUNNING);
            assertThat(jobAfter.getClaimedUntil()).isNotNull();

        } finally {
            executor.shutdownNow();
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key LIKE ?",
                    "users/1001/notes/2001/%uuid-postexp%");
            assetRepository.deleteById(image.getId());
        }
    }

    @Test
    void expiredBudgetAfterOrphanDeleteFailurePreservesReconcileCursorAndLease() {
        try {
            jdbcTemplate.update("DELETE FROM storage_reconcile_state");
            LocalDateTime now = LocalDateTime.now();
            reconcileStateRepository.saveAndFlush(new StorageReconcileState(
                    "orphan_storage_reconciler", "users/", "tok-keep-expired", 4L,
                    null, null, now, null, now));

            String orphanKey = "users/1001/notes/2001/confirmed/uuid-exp-orphan_a.png";
            AtomicLong recClock = new AtomicLong(1_000_000L);
            long recDeadline = recClock.get() + TimeUnit.MILLISECONDS.toNanos(200L);
            when(gcsService.listObjectsPage("users/", "tok-keep-expired", 200))
                    .thenReturn(new GcsService.ListedBlobPage(
                            List.of(new GcsService.ListedBlob(orphanKey, 777L, Instant.now())), "tok-next-skip"));
            org.mockito.Mockito.doAnswer(inv -> {
                recClock.addAndGet(TimeUnit.MILLISECONDS.toNanos(400L));
                throw new BusinessException(ErrorCode.COMMON500);
            }).when(gcsService).deleteFile(orphanKey, 777L);

            StorageCleanupOutboxService.ReconcileResult recRes =
                    storageCleanupOutboxService.reconcileOrphanStorageObjectsUntil(2, recDeadline, recClock::get);
            assertThat(recRes.deferred()).isTrue();
            verify(gcsService).deleteFile(orphanKey, 777L);
            StorageReconcileState stateAfter = reconcileStateRepository.findById("orphan_storage_reconciler").orElseThrow();
            // 미완료 페이지 커서 보존(tok-next-skip으로 전진 금지) 및 예산 만료 후 무제한 lease 해제 생략(lease TTL 보존)
            assertThat(stateAfter.getPageToken()).isEqualTo("tok-keep-expired");
            assertThat(stateAfter.getLeaseToken()).isNotNull();
            assertThat(outboxRepository.findAll()).extracting("objectKey").doesNotContain(orphanKey);

        } finally {
            jdbcTemplate.update("DELETE FROM storage_reconcile_state");
        }
    }

    @Test
    void retentionPruneTimesOutOnPostgresTableLock() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try {
            try (var connection = db.connect(); var lock = connection.createStatement()) {
                connection.setAutoCommit(false);
                lock.execute("LOCK TABLE run_dispatch_reservations IN ACCESS EXCLUSIVE MODE");
                var result = executor.submit(() -> reservationRetentionService.pruneExpiredReservations(
                        Duration.ofHours(24), Duration.ofHours(24), 10, 1, 1_500L));
                awaitBlockedStatement("DELETE FROM run_dispatch_reservations");
                assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .satisfies(ex -> assertThat(hasPostgresTimeoutSqlState(ex)).isTrue());
                connection.rollback();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void expiredPendingCleanupCommitsDueOutboxWithoutCallingGcsAfterCommit() {
        String key = "users/1001/notes/2001/assets/uuid-pending-due.png";
        Asset pending = expiredPendingAsset(key);
        AtomicLong clock = new AtomicLong();
        long budgetMs = 1_000L;
        AtomicLong dueInsert = expireBudgetAtOutboxCommit(key, clock, budgetMs);

        try {
            var result = assetsService.cleanupFailedUploadAssetsBounded(1, 10, budgetMs, clock::get);
            assertThat(result).isEqualTo(new AssetsService.BoundedMaintenanceResult(1, true));
            assertThat(assetRepository.findById(pending.getId())).isEmpty();
            var outbox = outboxRepository.findById(dueInsert.get()).orElseThrow();
            assertThat(outbox.getNotBefore()).isBeforeOrEqualTo(LocalDateTime.now());
            assertThat(outbox.getClaimToken()).isNull();
            verify(gcsService, never()).deleteFile(key);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key = ?", key);
            assetRepository.deleteById(pending.getId());
        }
    }

    @Test
    void expiredPendingCleanupRollsBackDeletionWhenDurableOutboxInsertFails() {
        String key = "users/1001/notes/2001/assets/uuid-outbox-rollback.png";
        Asset pending = expiredPendingAsset(key);
        jdbcTemplate.execute("""
                ALTER TABLE storage_cleanup_outbox ADD CONSTRAINT test_reject_outbox_insert
                CHECK (object_key <> 'users/1001/notes/2001/assets/uuid-outbox-rollback.png')
                """);
        try {
            var result = assetsService.cleanupFailedUploadAssetsBounded(1, 10, 5_000L, System::nanoTime);
            assertThat(result.processed()).isZero();
            assertThat(assetRepository.findById(pending.getId())).isPresent();
            assertThat(outboxRepository.existsByObjectKey(key)).isFalse();
            verify(gcsService, never()).deleteFile(key);
        } finally {
            jdbcTemplate.execute("ALTER TABLE storage_cleanup_outbox DROP CONSTRAINT test_reject_outbox_insert");
            assetRepository.deleteById(pending.getId());
        }
    }

    @Test
    void storageStageDefersWhenAnAssetSelectorWaitsOnPostgres() throws Exception {
        var result = runWhileTableLocked("assets", "from assets",
                () -> assetsService.cleanupFailedUploadAssetsBounded(1, 10, 1_500L, System::nanoTime));
        assertThat(result).isEqualTo(new AssetsService.BoundedMaintenanceResult(0, true));
    }

    @Test
    void storageStageDefersWhenTheDueOutboxSelectorWaitsOnPostgres() throws Exception {
        var result = runWhileTableLocked("storage_cleanup_outbox", "from storage_cleanup_outbox",
                () -> assetsService.cleanupFailedUploadAssetsBounded(1, 10, 1_500L, System::nanoTime));
        assertThat(result).isEqualTo(new AssetsService.BoundedMaintenanceResult(0, true));
    }

    @Test
    void thumbnailStageDefersWhenTheDueJobSelectorWaitsOnPostgres() throws Exception {
        // Isolate the SELECT from the preceding reaper, which targets the same table.
        org.mockito.Mockito.doReturn(0).when(thumbnailJobRepository)
                .markExhaustedExpiredRunningJobsFailedBounded(any(LocalDateTime.class), eq(1));
        var result = runWhileTableLocked("asset_thumbnail_jobs", "from asset_thumbnail_jobs",
                () -> thumbnailService.processDueThumbnailJobsBounded(1, 1_500L));
        assertThat(result).isEqualTo(new ThumbnailService.ThumbnailBatchResult(0, 0, true));
    }

    @Test
    void turnAttachmentCleanupSharesBudgetAcrossNoteLockAndDependencyQuery() throws Exception {
        String key = "users/1001/notes/2001/confirmed/uuid-turn-budget.png";
        Asset asset = turnAttachmentAsset(key);
        UUID attachmentId = expireTurnAttachment(asset);
        try {
            var result = runAcrossTwoLocks(
                    "SELECT note_id FROM notes WHERE note_id = " + ALICE_NOTE + " FOR UPDATE", "from notes",
                    "LOCK TABLE run_asset_dependencies IN ACCESS EXCLUSIVE MODE", "from run_asset_dependencies",
                    () -> assetsService.cleanupFailedUploadAssetsBounded(1, 10, 2_500L, System::nanoTime));
            assertThat(result).isEqualTo(new AssetsService.BoundedMaintenanceResult(0, true));
            assertThat(assetRepository.findById(asset.getId())).isPresent();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM turn_attachment_staging WHERE attachment_id = ?", Long.class, attachmentId))
                    .isEqualTo(1L);
            assertThat(outboxRepository.existsByObjectKey(key)).isFalse();
        } finally {
            jdbcTemplate.update("DELETE FROM turn_attachment_staging WHERE attachment_id = ?", attachmentId);
            assetRepository.deleteById(asset.getId());
        }
    }

    @Test
    void outboxDrainSharesBudgetAcrossAssetAndTurnReferenceQueries() throws Exception {
        String key = "users/1001/notes/2001/confirmed/uuid-outbox-reference.png";
        Long id = storageCleanupOutboxService.enqueueRequiresNew(key, null, LocalDateTime.now());
        try {
            var result = runAcrossTwoLocks(
                    "LOCK TABLE assets IN ACCESS EXCLUSIVE MODE", "from assets",
                    "LOCK TABLE turn_attachments IN ACCESS EXCLUSIVE MODE", "from turn_attachments",
                    () -> storageCleanupOutboxService.processDueOutboxItemsBounded(
                            10, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500L), System::nanoTime));
            assertThat(result).isEqualTo(new StorageCleanupOutboxService.OutboxBatchResult(0, true));
            assertThat(outboxRepository.findById(id).orElseThrow().getClaimToken()).isNull();
            verify(gcsService, never()).deleteFile(key);
        } finally {
            outboxRepository.deleteById(id);
        }
    }

    @Test
    void outboxDrainRollsBackCompletionWhenBudgetExpiresBetweenDeleteAndReferenceCheck() {
        String key = "users/1001/notes/2001/confirmed/uuid-outbox-completion.png";
        Long id = storageCleanupOutboxService.enqueueRequiresNew(key, null, LocalDateTime.now());
        AtomicLong clock = new AtomicLong();
        long deadline = TimeUnit.SECONDS.toNanos(2);
        AtomicLong deleted = new AtomicLong();
        org.mockito.Mockito.doAnswer(invocation -> {
            deleted.set(jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE id = ? AND claim_token = ?",
                    id, invocation.getArgument(1, String.class)));
            clock.set(deadline);
            return (int) deleted.get();
        }).when(outboxRepository).deleteIfOwned(eq(id), anyString());
        try {
            var result = storageCleanupOutboxService.processDueOutboxItemsBounded(10, deadline, clock::get);
            assertThat(result).isEqualTo(new StorageCleanupOutboxService.OutboxBatchResult(1, true));
            assertThat(deleted.get()).isEqualTo(1L);
            verify(outboxRepository, never()).existsByObjectKey(key);
            assertThat(outboxRepository.findById(id).orElseThrow().getClaimToken()).isNotNull();
            verify(gcsService).deleteFile(key);
        } finally {
            outboxRepository.deleteById(id);
        }
    }

    @Test
    void storageStageDefersWhenTheExpiredAttachmentSelectorWaitsOnPostgres() throws Exception {
        var result = runWhileTableLocked("turn_attachment_staging", "from turn_attachment_staging",
                () -> assetsService.cleanupFailedUploadAssetsBounded(1, 10, 1_500L, System::nanoTime));
        assertThat(result).isEqualTo(new AssetsService.BoundedMaintenanceResult(0, true));
    }

    @Test
    void expiredTurnAttachmentCleanupCommitsDueOutboxWithoutCallingGcsAfterCommit() {
        String key = "users/1001/notes/2001/confirmed/uuid-turn-due.png";
        Asset asset = turnAttachmentAsset(key);
        UUID attachmentId = expireTurnAttachment(asset);
        AtomicLong clock = new AtomicLong();
        long budgetMs = 1_000L;
        AtomicLong dueInsert = expireBudgetAtOutboxCommit(key, clock, budgetMs);

        try {
            var result = assetsService.cleanupFailedUploadAssetsBounded(1, 10, budgetMs, clock::get);
            assertThat(result).isEqualTo(new AssetsService.BoundedMaintenanceResult(1, true));
            assertThat(assetRepository.findById(asset.getId())).isEmpty();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM turn_attachment_staging WHERE attachment_id = ?", Long.class, attachmentId))
                    .isZero();
            var outbox = outboxRepository.findById(dueInsert.get()).orElseThrow();
            assertThat(outbox.getNotBefore()).isBeforeOrEqualTo(LocalDateTime.now());
            assertThat(outbox.getClaimToken()).isNull();
            verify(gcsService, never()).deleteFile(key);
        } finally {
            jdbcTemplate.update("DELETE FROM storage_cleanup_outbox WHERE object_key = ?", key);
            assetRepository.deleteById(asset.getId());
        }
    }

    private AtomicLong expireBudgetAtOutboxCommit(String key, AtomicLong clock, long budgetMs) {
        AtomicLong dueInsert = new AtomicLong();
        org.mockito.stubbing.Answer<StorageCleanupOutbox> expireAtCommit = invocation -> {
            StorageCleanupOutbox item = invocation.getArgument(0);
            entityManager.persist(item);
            entityManager.flush();
            dueInsert.set(item.getId());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    clock.set(TimeUnit.MILLISECONDS.toNanos(budgetMs));
                }
            });
            return item;
        };
        org.mockito.ArgumentMatcher<StorageCleanupOutbox> isTarget =
                item -> item != null && key.equals(item.getObjectKey());
        org.mockito.Mockito.doAnswer(expireAtCommit).when(outboxRepository)
                .saveAndFlush(org.mockito.ArgumentMatchers.argThat(isTarget));
        org.mockito.Mockito.doAnswer(expireAtCommit).when(outboxRepository)
                .save(org.mockito.ArgumentMatchers.argThat(isTarget));
        org.mockito.Mockito.doAnswer(invocation -> {
            throw new AssertionError("A due DELETE started after the maintenance deadline");
        }).when(gcsService).deleteFile(key);

        return dueInsert;
    }

    private Asset turnAttachmentAsset(String key) {
        Asset asset = Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("turn.png").fileSize(64L)
                .mimeType("image/png").objectKey(key)
                .purpose(AssetPurpose.TURN_ATTACHMENT).source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE)
                .build();
        asset.confirmMetadata("a".repeat(64), 64L, null, 8, 8, 64L);
        return assetRepository.saveAndFlush(asset);
    }

    private UUID expireTurnAttachment(Asset asset) {
        UUID attachmentId = turnAttachmentStagingService.createOrGetForConfirmedTurnAttachment(asset);
        jdbcTemplate.update("UPDATE turn_attachment_staging SET expires_at = now() - interval '1 hour' WHERE attachment_id = ?",
                attachmentId);
        return attachmentId;
    }

    private Asset expiredPendingAsset(String key) {
        return assetRepository.saveAndFlush(Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("expired.png").fileSize(64L)
                .mimeType("image/png").objectKey(key).source(Asset.AssetSource.upload).status(AssetStatus.PENDING)
                .uploadExpiresAt(LocalDateTime.now().minusHours(1)).build());
    }

    private enum AssetCleanupWrite {
        STAGING_GENERATION, STAGING_TRACKING, FAILED_ASSET_DELETE, PENDING_CONFIRMED_KEY
    }

    @ParameterizedTest
    @EnumSource(AssetCleanupWrite.class)
    void storageStagePreservesAssetRetryStateWhenBudgetExpiresAfterLookup(AssetCleanupWrite write) {
        String stagingKey = "users/1001/notes/2001/assets/uuid-budget-mutation.png";
        String confirmedKey = "users/1001/notes/2001/confirmed/uuid-budget-mutation.png";
        String replacementKey = "users/1001/notes/2001/confirmed/uuid-budget-replacement.png";
        Long generation = write == AssetCleanupWrite.STAGING_GENERATION ? 731L : null;
        String pendingKey = write == AssetCleanupWrite.PENDING_CONFIRMED_KEY ? confirmedKey : null;
        Asset asset = Asset.builder()
                .userId(ALICE).noteId(ALICE_NOTE).fileName("budget.png").fileSize(64L)
                .mimeType("image/png").objectKey(confirmedKey).source(Asset.AssetSource.upload)
                .status(AssetStatus.ACTIVE)
                .uploadExpiresAt(write == AssetCleanupWrite.STAGING_GENERATION
                        ? LocalDateTime.now().plusHours(1) : LocalDateTime.now().minusHours(1))
                .build();
        asset.claimPromotionIntent(pendingKey, stagingKey, generation, null, null);
        if (write == AssetCleanupWrite.FAILED_ASSET_DELETE) {
            asset.markUploadFailed(stagingKey, null);
        }
        Long assetId = assetRepository.saveAndFlush(asset).getId();
        org.mockito.Mockito.clearInvocations(assetRepository);

        AtomicLong clock = new AtomicLong();
        long budgetMs = 1_000L;
        org.mockito.Mockito.doAnswer(invocation -> {
            if (write == AssetCleanupWrite.PENDING_CONFIRMED_KEY) {
                // The scan saw a matching active key. Commit a concurrent change before the fresh read.
                try (var connection = db.connect();
                     var update = connection.prepareStatement("UPDATE assets SET object_key = ? WHERE id = ?")) {
                    update.setString(1, replacementKey);
                    update.setLong(2, assetId);
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
            }
            Asset selected = entityManager.find(Asset.class, assetId);
            assertThat(selected).isNotNull();
            clock.set(TimeUnit.MILLISECONDS.toNanos(budgetMs));
            return Optional.of(selected);
        }).when(assetRepository).findById(assetId);

        try {
            var result = assetsService.cleanupFailedUploadAssetsBounded(1, 10, budgetMs, clock::get);
            assertThat(result).isEqualTo(new AssetsService.BoundedMaintenanceResult(0, true));
            verify(assetRepository).findById(assetId);
            verify(assetRepository, never()).saveAndFlush(any(Asset.class));
            verify(assetRepository, never()).delete(any(Asset.class));
            assertThat(jdbcTemplate.queryForMap("""
                    SELECT object_key, staging_object_key, staging_generation, pending_confirmed_object_key, status
                    FROM assets WHERE id = ?
                    """, assetId))
                    .containsEntry("staging_object_key", stagingKey)
                    .containsEntry("staging_generation", generation)
                    .containsEntry("pending_confirmed_object_key", pendingKey)
                    .containsEntry("object_key", pendingKey == null ? confirmedKey : replacementKey)
                    .containsEntry("status", asset.getStatus().name());
            switch (write) {
                case STAGING_GENERATION -> verify(gcsService).deleteFile(stagingKey, generation);
                case STAGING_TRACKING, FAILED_ASSET_DELETE -> verify(gcsService).deleteFile(stagingKey);
                case PENDING_CONFIRMED_KEY -> verify(gcsService, never()).deleteFile(stagingKey);
            }
        } finally {
            jdbcTemplate.update("DELETE FROM assets WHERE id = ?", assetId);
        }
    }

    private <T> T runWhileTableLocked(String table, String blockedQuery, Callable<T> work) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try (var connection = db.connect(); var lock = connection.createStatement()) {
            connection.setAutoCommit(false);
            lock.execute("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE");
            var result = executor.submit(work);
            awaitBlockedStatement(blockedQuery);
            return result.get(2, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    private <T> T runAcrossTwoLocks(
            String firstLock, String firstQuery, String secondLock, String secondQuery, Callable<T> work)
            throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try (var first = db.connect(); var second = db.connect();
             var firstStatement = first.createStatement(); var secondStatement = second.createStatement()) {
            first.setAutoCommit(false);
            second.setAutoCommit(false);
            firstStatement.execute(firstLock);
            secondStatement.execute(secondLock);
            var result = executor.submit(work);
            awaitBlockedStatement(firstQuery);
            Thread.sleep(1_300L);
            first.commit();
            awaitBlockedStatement(secondQuery);
            return result.get(1_750L, TimeUnit.MILLISECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    private void awaitBlockedStatement(String queryFragment) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        do {
            boolean blocked = Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock'
                          AND strpos(lower(query), lower(?)) > 0
                    )
                    """, Boolean.class, queryFragment));
            if (blocked) {
                return;
            }
            Thread.sleep(10L);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("PostgreSQL did not block at " + queryFragment);
    }

    private static byte[] tinyImage(String format) throws java.io.IOException {
        var out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), format, out)).isTrue();
        return out.toByteArray();
    }

    private static boolean hasPostgresTimeoutSqlState(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof java.sql.SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                if ("55P03".equals(state) || "57014".equals(state)) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private void holdJobRowLock(Long jobId, java.util.concurrent.CountDownLatch lockHeld, long holdMs) {
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(status -> {
            thumbnailJobRepository.findByIdForUpdate(jobId).orElseThrow();
            lockHeld.countDown();
            try {
                Thread.sleep(holdMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void insertReservationRow(UUID reservationId, String operation, String bindingKey, UUID runId,
                                      String state, Timestamp commitExpiresAt, Timestamp updatedAt) {
        jdbcTemplate.update("""
                INSERT INTO run_dispatch_reservations (
                    reservation_id, operation, binding_key, user_id, run_id,
                    request_fingerprint, generation, state, task_name,
                    wake_proven_at, commit_expires_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, NULL, 1, ?, ?, NULL, ?, ?, ?)
                """,
                reservationId, operation, bindingKey, ALICE, runId,
                state, "projects/p/locations/asia-northeast3/queues/q/tasks/" + reservationId,
                commitExpiresAt, updatedAt, updatedAt);
    }

    private void insertAiRunRow(UUID runId, String status, Timestamp createdAt, Timestamp completedAt,
                                java.util.List<UUID> createdMsgIds) {
        UUID userMsgId = UUID.randomUUID();
        UUID assistantMsgId = UUID.randomUUID();
        createdMsgIds.add(userMsgId);
        createdMsgIds.add(assistantMsgId);
        jdbcTemplate.update("""
                INSERT INTO chat_messages (
                    message_id, note_id, role, status, user_input, plain_text, created_at
                ) VALUES (?, ?, 'USER', 'COMPLETED', '{"text":"q"}'::jsonb, ?, ?)
                """, userMsgId, ALICE_NOTE, "v12-retention-u-" + runId, createdAt);
        jdbcTemplate.update("""
                INSERT INTO chat_messages (
                    message_id, note_id, role, status, created_at
                ) VALUES (?, ?, 'ASSISTANT', 'STREAMING', ?)
                """, assistantMsgId, ALICE_NOTE, createdAt);

        int attempt = "PENDING".equals(status) ? 0 : 1;
        String fenceToken = attempt >= 1 ? "fence-" + runId.toString().substring(0, 8) : null;
        Timestamp startedAt = attempt >= 1 ? createdAt : null;
        String disposition = "COMPLETED".equals(status) ? "substantive" : null;
        String cancelCause = "CANCELED".equals(status) ? "user_requested" : null;
        String cancelFrom = "CANCELED".equals(status) ? "RUNNING" : null;
        Timestamp cancelAt = "CANCELED".equals(status) ? createdAt : null;
        jdbcTemplate.update("""
                INSERT INTO ai_runs (
                    run_id, request_id, user_id, note_id,
                    user_message_id, user_message_role, assistant_message_id, assistant_message_role,
                    status, attempt, fence_token, request_fingerprint,
                    request_snapshot, policy_snapshot, budget_policy_version,
                    request_deadline_at, response_disposition,
                    cancel_cause, cancel_requested_from, cancel_requested_at,
                    created_at, started_at, completed_at
                ) VALUES (
                    ?, ?, ?, ?,
                    ?, 'USER', ?, 'ASSISTANT',
                    ?, ?, ?, ?,
                    '{"input":{"text":"q"}}'::jsonb, '{"budget_policy_version":"budget-v1"}'::jsonb, 'budget-v1',
                    ?, ?,
                    ?, ?, ?,
                    ?, ?, ?
                )
                """,
                runId, "req-" + runId, ALICE, ALICE_NOTE,
                userMsgId, assistantMsgId,
                status, attempt, fenceToken, "a".repeat(64),
                Timestamp.from(createdAt.toInstant().plusSeconds(180)), disposition,
                cancelCause, cancelFrom, cancelAt,
                createdAt, startedAt, completedAt);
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
    static class StubJobDependencies {
        @Bean
        BrainRunClient brainRunClient() {
            return mock(BrainRunClient.class);
        }

        @Bean
        @Primary
        GcsService stubGcsService() {
            GcsService mock = mock(GcsService.class);
            when(mock.listObjectsPage(anyString(), any(), org.mockito.ArgumentMatchers.anyInt()))
                    .thenReturn(new GcsService.ListedBlobPage(List.of(), null));
            return mock;
        }
    }
}
