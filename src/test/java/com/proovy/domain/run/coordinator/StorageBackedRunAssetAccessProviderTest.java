package com.proovy.domain.run.coordinator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.proovy.domain.run.entity.AiRun;
import com.proovy.domain.run.snapshot.RunAssetAccess;
import com.proovy.global.infra.gcs.GcsService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class StorageBackedRunAssetAccessProviderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-11-16T00:00:00Z");

    private JdbcTemplate jdbc;
    private GcsService gcsService;
    private StorageBackedRunAssetAccessProvider provider;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        gcsService = mock(GcsService.class);
        provider = new StorageBackedRunAssetAccessProvider(
                jdbc, gcsService, 15, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void textOnlyRunReturnsNoneWithoutDbOrSigningCalls() {
        AiRun run = mockRun(UUID.randomUUID(), 10L, 20L, MAPPER.createObjectNode().put("text", "2+2"),
                NOW.plusSeconds(180));

        RunAssetAccess access = provider.accessFor(run, null);

        assertThat(access).isEqualTo(RunAssetAccess.NONE);
        verifyNoInteractions(jdbc, gcsService);
    }

    @Test
    void approvedViewerFocusAndTurnAttachmentsReceiveFreshSignedReadUrls() {
        UUID runId = UUID.randomUUID();
        UUID userMsgId = UUID.randomUUID();
        UUID approvedAttachmentId = UUID.randomUUID();
        UUID unapprovedAttachmentId = UUID.randomUUID();

        ObjectNode snapshot = MAPPER.createObjectNode();
        String viewerSha = "a".repeat(64);
        snapshot.putObject("viewer_context")
                .put("asset_id", "301")
                .put("sha256", viewerSha)
                .put("byte_size", 1024L);
        ArrayNode attachments = snapshot.putArray("turn_attachments");
        attachments.addObject().put("attachment_id", approvedAttachmentId.toString());
        attachments.addObject().put("attachment_id", unapprovedAttachmentId.toString());

        AiRun run = mockRun(runId, userMsgId, 10L, 20L, snapshot, NOW.plusSeconds(180));

        when(jdbc.query(anyString(), any(RowMapper.class), eq(runId), eq(20L), eq(301L), eq(10L), eq(10L)))
                .thenAnswer(inv -> mapViewerAssetRow(
                        inv.getArgument(1), "users/10/notes/20/assets/viewer.pdf", viewerSha, 1024L));
        when(jdbc.query(anyString(), any(RowMapper.class),
                eq(20L), eq(userMsgId), eq(10L), eq(10L), eq(approvedAttachmentId), eq(unapprovedAttachmentId)))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    RowMapper<?> mapper = inv.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getObject("attachment_id", UUID.class)).thenReturn(approvedAttachmentId);
                    when(rs.getString("object_key")).thenReturn("users/10/notes/20/attachments/att.jpg");
                    when(rs.getString("sha256")).thenReturn("c".repeat(64));
                    when(rs.getLong("byte_size")).thenReturn(512L);
                    when(rs.wasNull()).thenReturn(false);
                    return List.of(mapper.mapRow(rs, 0));
                });

        when(gcsService.generatePresignedReadUrl("users/10/notes/20/assets/viewer.pdf", 3))
                .thenReturn("https://mac.ts.net/bucket/users/10/notes/20/assets/viewer.pdf?sig=v");
        when(gcsService.generatePresignedReadUrl("users/10/notes/20/attachments/att.jpg", 3))
                .thenReturn("https://mac.ts.net/bucket/users/10/notes/20/attachments/att.jpg?sig=a");

        RunAssetAccess access = provider.accessFor(run, null);

        assertThat(access.viewerReadUrl())
                .isEqualTo("https://mac.ts.net/bucket/users/10/notes/20/assets/viewer.pdf?sig=v");
        assertThat(access.turnAttachmentReadUrls())
                .containsOnlyKeys(approvedAttachmentId.toString())
                .doesNotContainKey(unapprovedAttachmentId.toString())
                .containsEntry(approvedAttachmentId.toString(),
                        "https://mac.ts.net/bucket/users/10/notes/20/attachments/att.jpg?sig=a");
        verify(gcsService).generatePresignedReadUrl("users/10/notes/20/assets/viewer.pdf", 3);
        verify(gcsService).generatePresignedReadUrl("users/10/notes/20/attachments/att.jpg", 3);
    }

    @Test
    void activeNotePdfsReceiveFreshSignedUrlsEvenWithoutViewerContext() {
        UUID runId = UUID.randomUUID();
        String pdfSha = "d".repeat(64);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.putArray("active_note_pdfs")
                .addObject()
                .put("asset_id", "401")
                .put("file_name", "workbook.pdf")
                .put("sha256", pdfSha)
                .put("page_count", 24)
                .put("index_status", "READY");

        AiRun run = mockRun(runId, UUID.randomUUID(), 10L, 20L, snapshot, NOW.plusSeconds(300));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(20L), eq(10L), eq(10L), eq(401L)))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    RowMapper<?> mapper = inv.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getLong("id")).thenReturn(401L);
                    when(rs.getString("object_key")).thenReturn("users/10/notes/20/assets/workbook.pdf");
                    when(rs.getString("sha256")).thenReturn(pdfSha);
                    when(rs.getObject("page_count")).thenReturn(24);
                    return List.of(mapper.mapRow(rs, 0));
                });
        when(gcsService.generatePresignedReadUrl("users/10/notes/20/assets/workbook.pdf", 5))
                .thenReturn("https://mac.ts.net/bucket/users/10/notes/20/assets/workbook.pdf?sig=p");

        RunAssetAccess access = provider.accessFor(run, null);

        assertThat(access.viewerReadUrl()).isNull();
        assertThat(access.activeNotePdfReadUrls())
                .containsOnlyKeys("401")
                .containsEntry("401", "https://mac.ts.net/bucket/users/10/notes/20/assets/workbook.pdf?sig=p");
    }

    @Test
    void turnAttachmentsWithoutUserMessageIdFailClosed() {
        UUID runId = UUID.randomUUID();
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.putArray("turn_attachments").addObject().put("attachment_id", UUID.randomUUID().toString());
        AiRun run = mockRun(runId, null, 10L, 20L, snapshot, NOW.plusSeconds(300));

        RunAssetAccess access = provider.accessFor(run, null);

        assertThat(access).isEqualTo(RunAssetAccess.NONE);
        verifyNoInteractions(jdbc, gcsService);
    }

    @Test
    void expiredDeadlineSkipsSigningBeforeAtAndAfterDeadlineAndMidLoop() {
        UUID runId = UUID.randomUUID();
        String sha = "e".repeat(64);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.putObject("viewer_context")
                .put("asset_id", "301")
                .put("sha256", sha)
                .put("byte_size", 1024L);
        AiRun runAt = mockRun(runId, UUID.randomUUID(), 10L, 20L, snapshot, NOW);
        AiRun runPast = mockRun(runId, UUID.randomUUID(), 10L, 20L, snapshot, NOW.minusSeconds(1));

        assertThat(provider.accessFor(runAt, null)).isEqualTo(RunAssetAccess.NONE);
        assertThat(provider.accessFor(runPast, null)).isEqualTo(RunAssetAccess.NONE);
        verifyNoInteractions(jdbc, gcsService);

        // deadline 직전(1초 남음)에는 1분 TTL로 서명한다
        AiRun runBefore = mockRun(runId, UUID.randomUUID(), 10L, 20L, snapshot, NOW.plusSeconds(1));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(runId), eq(20L), eq(301L), eq(10L), eq(10L)))
                .thenAnswer(inv -> mapViewerAssetRow(
                        inv.getArgument(1), "users/10/notes/20/assets/viewer.pdf", sha, 1024L));
        when(gcsService.generatePresignedReadUrl("users/10/notes/20/assets/viewer.pdf", 1))
                .thenReturn("https://mac.ts.net/bucket/users/10/notes/20/assets/viewer.pdf?sig=lastsec");
        assertThat(provider.accessFor(runBefore, null).viewerReadUrl())
                .isEqualTo("https://mac.ts.net/bucket/users/10/notes/20/assets/viewer.pdf?sig=lastsec");

        // 다중 PDF 서명 루프 도중 deadline을 지나면 남은 PDF는 서명하지 않고 중단한다
        java.util.concurrent.atomic.AtomicInteger ticks = new java.util.concurrent.atomic.AtomicInteger();
        Clock advancingClock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return ticks.getAndIncrement() < 2 ? NOW : NOW.plusSeconds(2);
            }
        };
        StorageBackedRunAssetAccessProvider advancingProvider =
                new StorageBackedRunAssetAccessProvider(jdbc, gcsService, 15, advancingClock);
        ObjectNode multiPdfSnapshot = MAPPER.createObjectNode();
        var pdfs = multiPdfSnapshot.putArray("active_note_pdfs");
        pdfs.addObject().put("asset_id", "401").put("file_name", "a.pdf").put("sha256", sha)
                .put("page_count", 5).put("index_status", "NOT_INDEXED");
        pdfs.addObject().put("asset_id", "402").put("file_name", "b.pdf").put("sha256", sha)
                .put("page_count", 5).put("index_status", "NOT_INDEXED");
        AiRun multiRun = mockRun(runId, UUID.randomUUID(), 10L, 20L, multiPdfSnapshot, NOW.plusSeconds(1));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(20L), eq(10L), eq(10L), eq(401L), eq(402L)))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    RowMapper<Object> mapper = inv.getArgument(1);
                    java.sql.ResultSet rs1 = mock(java.sql.ResultSet.class);
                    when(rs1.getLong("id")).thenReturn(401L);
                    when(rs1.getString("object_key")).thenReturn("users/10/notes/20/assets/a.pdf");
                    when(rs1.getString("sha256")).thenReturn(sha);
                    when(rs1.getObject("page_count")).thenReturn(5);
                    java.sql.ResultSet rs2 = mock(java.sql.ResultSet.class);
                    when(rs2.getLong("id")).thenReturn(402L);
                    when(rs2.getString("object_key")).thenReturn("users/10/notes/20/assets/b.pdf");
                    when(rs2.getString("sha256")).thenReturn(sha);
                    when(rs2.getObject("page_count")).thenReturn(5);
                    return List.of(mapper.mapRow(rs1, 0), mapper.mapRow(rs2, 0));
                });
        when(gcsService.generatePresignedReadUrl("users/10/notes/20/assets/a.pdf", 1))
                .thenReturn("https://mac.ts.net/bucket/users/10/notes/20/assets/a.pdf?sig=1");

        RunAssetAccess partial = advancingProvider.accessFor(multiRun, null);
        assertThat(partial.activeNotePdfReadUrls()).containsOnlyKeys("401");
        verify(gcsService).generatePresignedReadUrl("users/10/notes/20/assets/a.pdf", 1);
    }

    @Test
    void attachmentWithDeletedOrRevokedSourceAssetSkipsSigningWhileLegacyNullProvenanceWorks() {
        UUID runId = UUID.randomUUID();
        UUID userMsgId = UUID.randomUUID();
        UUID legacyAttachmentId = UUID.randomUUID();
        UUID revokedAttachmentId = UUID.randomUUID();

        ObjectNode snapshot = MAPPER.createObjectNode();
        ArrayNode attachments = snapshot.putArray("turn_attachments");
        attachments.addObject().put("attachment_id", legacyAttachmentId.toString());
        attachments.addObject().put("attachment_id", revokedAttachmentId.toString());

        AiRun run = mockRun(runId, userMsgId, 10L, 20L, snapshot, NOW.plusSeconds(300));
        when(jdbc.query(anyString(), any(RowMapper.class),
                eq(20L), eq(userMsgId), eq(10L), eq(10L), eq(legacyAttachmentId), eq(revokedAttachmentId)))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    RowMapper<Object> mapper = inv.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getObject("attachment_id", UUID.class)).thenReturn(legacyAttachmentId);
                    when(rs.getString("object_key")).thenReturn("users/10/notes/20/attachments/legacy.png");
                    when(rs.getString("sha256")).thenReturn("f".repeat(64));
                    when(rs.getLong("byte_size")).thenReturn(128L);
                    when(rs.wasNull()).thenReturn(false);
                    return List.of(mapper.mapRow(rs, 0));
                });
        when(gcsService.generatePresignedReadUrl("users/10/notes/20/attachments/legacy.png", 5))
                .thenReturn("https://mac.ts.net/bucket/users/10/notes/20/attachments/legacy.png?sig=l");

        RunAssetAccess access = provider.accessFor(run, null);

        assertThat(access.turnAttachmentReadUrls())
                .containsOnlyKeys(legacyAttachmentId.toString())
                .doesNotContainKey(revokedAttachmentId.toString());
        verify(gcsService).generatePresignedReadUrl("users/10/notes/20/attachments/legacy.png", 5);
    }

    @Test
    void unapprovedOrMalformedAssetsDoNotReceiveReadUrls() {
        UUID runId = UUID.randomUUID();
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.putObject("viewer_context").put("asset_id", "999");
        snapshot.putArray("turn_attachments").addObject().put("attachment_id", "not-a-uuid");

        AiRun run = mockRun(runId, 10L, 20L, snapshot, NOW.plusSeconds(3600));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(runId), eq(20L), eq(999L), eq(10L), eq(10L)))
                .thenReturn(List.of());

        RunAssetAccess access = provider.accessFor(run, null);

        assertThat(access).isEqualTo(RunAssetAccess.NONE);
        verifyNoInteractions(gcsService);
    }

    @Test
    void ttlClampsToDefaultMaxMinutes() {
        UUID runId = UUID.randomUUID();
        ObjectNode snapshot = MAPPER.createObjectNode();
        String viewerSha = "b".repeat(64);
        snapshot.putObject("viewer_context")
                .put("asset_id", "55")
                .put("sha256", viewerSha)
                .put("byte_size", 2048L);
        AiRun run = mockRun(runId, 1L, 2L, snapshot, NOW.plusSeconds(7200));

        when(jdbc.query(anyString(), any(RowMapper.class), eq(runId), eq(2L), eq(55L), eq(1L), eq(1L)))
                .thenAnswer(inv -> mapViewerAssetRow(
                        inv.getArgument(1), "users/1/notes/2/assets/x.pdf", viewerSha, 2048L));
        when(gcsService.generatePresignedReadUrl(anyString(), anyInt()))
                .thenReturn("https://mac.ts.net/bucket/users/1/notes/2/assets/x.pdf?sig=x");

        provider.accessFor(run, null);

        verify(gcsService).generatePresignedReadUrl("users/1/notes/2/assets/x.pdf", 15);
    }

    private static List<Object> mapViewerAssetRow(
            RowMapper<?> mapper, String objectKey, String sha256, long fileSize) throws java.sql.SQLException {
        java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        when(rs.getString("object_key")).thenReturn(objectKey);
        when(rs.getString("sha256")).thenReturn(sha256);
        when(rs.getLong("file_size")).thenReturn(fileSize);
        when(rs.wasNull()).thenReturn(false);
        return List.of(mapper.mapRow(rs, 0));
    }

    private static AiRun mockRun(UUID runId, long userId, long noteId, ObjectNode snapshot, Instant deadline) {
        return mockRun(runId, UUID.randomUUID(), userId, noteId, snapshot, deadline);
    }

    private static AiRun mockRun(
            UUID runId, UUID userMessageId, long userId, long noteId, ObjectNode snapshot, Instant deadline) {
        AiRun run = mock(AiRun.class);
        when(run.getId()).thenReturn(runId);
        when(run.getUserMessageId()).thenReturn(userMessageId);
        when(run.getUserId()).thenReturn(userId);
        when(run.getNoteId()).thenReturn(noteId);
        when(run.getRequestSnapshot()).thenReturn(snapshot);
        when(run.getRequestDeadlineAt()).thenReturn(deadline);
        return run;
    }
}
