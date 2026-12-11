package com.proovy.domain.asset.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.note.repository.NoteRepository;
import com.proovy.domain.run.admission.RunAssetDeletionGuard;
import com.proovy.domain.run.snapshot.RunSnapshotProperties;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.gcs.GcsService;
import com.proovy.global.infra.thumbnail.ThumbnailService;
import com.proovy.global.response.ErrorCode;
import jakarta.persistence.EntityManager;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

class AssetsDeletionRaceTest {

    @Test
    void deleteAssetClearsCacheAndThrowsAsset4041WhenConcurrentlyDeletedDuringNoteLock() {
        AssetRepository assetRepository = mock(AssetRepository.class);
        RunAssetDeletionGuard deletionGuard = mock(RunAssetDeletionGuard.class);
        StorageCleanupOutboxService outboxService = mock(StorageCleanupOutboxService.class);
        EntityManager entityManager = mock(EntityManager.class);

        AssetsServiceImpl service = new AssetsServiceImpl(
                assetRepository,
                mock(NoteRepository.class),
                mock(GcsService.class),
                mock(ThumbnailService.class),
                deletionGuard,
                mock(AssetContentValidator.class),
                outboxService,
                mock(PlatformTransactionManager.class),
                mock(ApplicationContext.class));
        ReflectionTestUtils.setField(service, "entityManager", entityManager);

        Asset preLock = Asset.builder()
                .userId(10L).noteId(20L).purpose(AssetPurpose.NOTE_ASSET)
                .fileName("a.pdf").fileSize(100L).mimeType("application/pdf")
                .objectKey("k").source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE)
                .build();
        ReflectionTestUtils.setField(preLock, "id", 300L);

        when(assetRepository.findById(300L))
                .thenReturn(Optional.of(preLock))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.deleteAsset(10L, 300L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.ASSET4041);

        InOrder order = inOrder(deletionGuard, entityManager, assetRepository);
        order.verify(deletionGuard).requireNoRunDependency(List.of(20L), List.of(300L));
        order.verify(entityManager).clear();
        order.verify(assetRepository).findById(300L);
        verify(entityManager, never()).refresh(any());
        verify(assetRepository, never()).delete(any());
        verifyNoInteractions(outboxService);
    }

    @Test
    void deleteAssetRequeriesFreshAssetAfterNoteLockBeforeCollectingOutboxTargets() {
        AssetRepository assetRepository = mock(AssetRepository.class);
        RunAssetDeletionGuard deletionGuard = mock(RunAssetDeletionGuard.class);
        StorageCleanupOutboxService outboxService = mock(StorageCleanupOutboxService.class);
        EntityManager entityManager = mock(EntityManager.class);

        AssetsServiceImpl service = new AssetsServiceImpl(
                assetRepository,
                mock(NoteRepository.class),
                mock(GcsService.class),
                mock(ThumbnailService.class),
                deletionGuard,
                mock(AssetContentValidator.class),
                outboxService,
                mock(PlatformTransactionManager.class),
                mock(ApplicationContext.class));
        ReflectionTestUtils.setField(service, "entityManager", entityManager);

        Asset stale = Asset.builder()
                .userId(10L).noteId(20L).purpose(AssetPurpose.NOTE_ASSET)
                .fileName("a.png").fileSize(100L).mimeType("image/png")
                .objectKey("k").source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE)
                .build();
        ReflectionTestUtils.setField(stale, "id", 301L);

        Asset fresh = Asset.builder()
                .userId(10L).noteId(20L).purpose(AssetPurpose.NOTE_ASSET)
                .fileName("a.png").fileSize(100L).mimeType("image/png")
                .objectKey("k").thumbnailObjectKey("thumb-k")
                .source(Asset.AssetSource.upload).status(AssetStatus.ACTIVE)
                .build();
        ReflectionTestUtils.setField(fresh, "id", 301L);

        when(assetRepository.findById(301L))
                .thenReturn(Optional.of(stale))
                .thenReturn(Optional.of(fresh));
        when(outboxService.collectTargets(anyList())).thenReturn(List.of());

        service.deleteAsset(10L, 301L);

        verify(outboxService).collectTargets(List.of(fresh));
        verify(assetRepository).delete(fresh);
    }

    @Test
    @SuppressWarnings("unchecked")
    void expiredCleanupSkipsAssetDeletionWhenStagingWasConcurrentlyBoundUnderNoteLock() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AssetRepository assetRepository = mock(AssetRepository.class);
        StorageCleanupOutboxService outboxService = mock(StorageCleanupOutboxService.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(new SimpleTransactionStatus());

        TurnAttachmentStagingService stagingService = new TurnAttachmentStagingService(
                jdbc,
                mock(RunSnapshotProperties.class),
                assetRepository,
                txManager,
                Clock.fixed(Instant.parse("2026-11-26T10:00:00Z"), ZoneOffset.UTC));

        UUID attId = UUID.randomUUID();
        when(jdbc.query(anyString(), any(RowMapper.class), any(Timestamp.class), any(Integer.class)))
                .thenAnswer(inv -> {
                    RowMapper<Object> mapper = inv.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getObject("attachment_id", UUID.class)).thenReturn(attId);
                    when(rs.getLong("asset_id")).thenReturn(500L);
                    when(rs.getLong("note_id")).thenReturn(20L);
                    return List.of(mapper.mapRow(rs, 0));
                });
        when(jdbc.query(anyString(), any(RowMapper.class), any(Long.class)))
                .thenReturn(List.of(20L));
        when(jdbc.queryForObject(anyString(), any(Class.class), any(Long.class)))
                .thenReturn(false);
        when(jdbc.query(anyString(), any(RowMapper.class), any(UUID.class), any(Timestamp.class)))
                .thenReturn(List.of());

        int cleaned = stagingService.cleanupExpiredUnboundAttachments(outboxService);

        assertThat(cleaned).isZero();
        verifyNoInteractions(assetRepository, outboxService);
    }
}
