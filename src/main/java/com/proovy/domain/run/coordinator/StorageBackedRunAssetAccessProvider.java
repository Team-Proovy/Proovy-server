package com.proovy.domain.run.coordinator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.proovy.domain.run.entity.AiRun;
import com.proovy.domain.run.snapshot.RunAssetAccess;
import com.proovy.global.infra.gcs.GcsService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 전달 시점마다 DB 승인 상태(run 의존성·노트 소유·asset ACTIVE)를 확인한 뒤에만
 * 단기 V4 GET Signed URL을 발급하는 {@link RunAssetAccessProvider}.
 * <p>
 * URL은 DB에 저장하거나 로그로 남기지 않으며, viewer_context/turn_attachments가 없는
 * 텍스트 전용 run에서는 DB 조회와 서명 없이 {@link RunAssetAccess#NONE}을 반환한다.
 */
public class StorageBackedRunAssetAccessProvider implements RunAssetAccessProvider {

    private static final String APPROVED_VIEWER_OBJECT_KEY_SQL = """
            SELECT a.object_key, a.sha256, a.file_size
            FROM run_asset_dependencies d
            JOIN assets a ON a.id = d.asset_id AND a.note_id = d.note_id
            JOIN notes n ON n.note_id = d.note_id
            WHERE d.run_id = ?
              AND d.note_id = ?
              AND d.asset_id = ?
              AND d.dependency_kind = 'VIEWER_FOCUS'
              AND a.user_id = ?
              AND a.status = 'ACTIVE'
              AND a.purpose = 'NOTE_ASSET'
              AND n.user_id = ?
              AND n.status = 'ACTIVE'
            """;

    private record ApprovedViewerAsset(String objectKey, String sha256, Long fileSize) {
    }

    private record AttachmentClaim(UUID attachmentId, String expectedSha256, Long expectedByteSize) {
    }

    private record ActiveNotePdfClaim(long assetId, String expectedSha256, Integer expectedPageCount) {
    }

    private final JdbcTemplate jdbc;
    private final GcsService gcsService;
    private final int defaultTtlMinutes;
    private final Clock clock;

    public StorageBackedRunAssetAccessProvider(JdbcTemplate jdbc, GcsService gcsService, int defaultTtlMinutes) {
        this(jdbc, gcsService, defaultTtlMinutes, Clock.systemUTC());
    }

    StorageBackedRunAssetAccessProvider(JdbcTemplate jdbc, GcsService gcsService, int defaultTtlMinutes, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.gcsService = Objects.requireNonNull(gcsService, "gcsService");
        if (defaultTtlMinutes <= 0) {
            throw new IllegalArgumentException("defaultTtlMinutes must be positive");
        }
        this.defaultTtlMinutes = defaultTtlMinutes;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public RunAssetAccess accessFor(AiRun run, ClaimedRun claim) {
        Objects.requireNonNull(run, "run");
        JsonNode snapshot = run.getRequestSnapshot();
        if (snapshot == null || snapshot.isNull()) {
            return RunAssetAccess.NONE;
        }

        Instant deadline = run.getRequestDeadlineAt();
        if (isExpired(deadline)) {
            return RunAssetAccess.NONE;
        }

        Long viewerAssetId = extractViewerAssetId(snapshot);
        List<AttachmentClaim> attachmentClaims = extractAttachmentClaims(snapshot);
        List<ActiveNotePdfClaim> activeNotePdfClaims = extractActiveNotePdfClaims(snapshot);
        if (viewerAssetId == null && attachmentClaims.isEmpty() && activeNotePdfClaims.isEmpty()) {
            return RunAssetAccess.NONE;
        }

        int ttlMinutes = computeTtlMinutes(deadline);
        String viewerReadUrl = viewerAssetId != null ? resolveViewerReadUrl(run, viewerAssetId, ttlMinutes, deadline) : null;
        Map<String, String> attachmentUrls = attachmentClaims.isEmpty()
                ? Map.of()
                : resolveAttachmentReadUrls(run, attachmentClaims, ttlMinutes, deadline);
        Map<String, String> activeNotePdfUrls = activeNotePdfClaims.isEmpty()
                ? Map.of()
                : resolveActiveNotePdfReadUrls(run, activeNotePdfClaims, ttlMinutes, deadline);

        if (viewerReadUrl == null && attachmentUrls.isEmpty() && activeNotePdfUrls.isEmpty()) {
            return RunAssetAccess.NONE;
        }
        return new RunAssetAccess(null, viewerReadUrl, attachmentUrls, activeNotePdfUrls);
    }

    private String resolveViewerReadUrl(AiRun run, long viewerAssetId, int ttlMinutes, Instant deadline) {
        JsonNode viewerNode = run.getRequestSnapshot().path("viewer_context");
        String expectedSha256 = viewerNode.path("sha256").isTextual()
                ? viewerNode.path("sha256").asText()
                : null;
        Long expectedByteSize = viewerNode.path("byte_size").isIntegralNumber()
                ? viewerNode.path("byte_size").asLong()
                : null;

        List<ApprovedViewerAsset> rows = jdbc.query(
                APPROVED_VIEWER_OBJECT_KEY_SQL,
                (rs, rowNum) -> {
                    long rawSize = rs.getLong("file_size");
                    return new ApprovedViewerAsset(
                            rs.getString("object_key"),
                            rs.getString("sha256"),
                            rs.wasNull() ? null : rawSize
                    );
                },
                run.getId(),
                run.getNoteId(),
                viewerAssetId,
                run.getUserId(),
                run.getUserId()
        );
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        ApprovedViewerAsset row = rows.getFirst();
        if (row.objectKey() == null || row.objectKey().isBlank()) {
            return null;
        }
        if (expectedSha256 != null && !expectedSha256.equals(row.sha256())) {
            return null;
        }
        if (expectedByteSize != null && (row.fileSize() == null || !expectedByteSize.equals(row.fileSize()))) {
            return null;
        }
        if (isExpired(deadline)) {
            return null;
        }
        return gcsService.generatePresignedReadUrl(row.objectKey(), ttlMinutes);
    }

    private Map<String, String> resolveAttachmentReadUrls(
            AiRun run, List<AttachmentClaim> claims, int ttlMinutes, Instant deadline) {
        UUID userMessageId = run.getUserMessageId();
        if (userMessageId == null) {
            return Map.of();
        }
        Map<UUID, AttachmentClaim> byId = new LinkedHashMap<>();
        for (AttachmentClaim claim : claims) {
            byId.put(claim.attachmentId(), claim);
        }
        String placeholders = String.join(", ", Collections.nCopies(byId.size(), "?"));
        String sql = """
                SELECT ta.attachment_id, ta.object_key, ta.sha256, ta.byte_size
                FROM turn_attachments ta
                JOIN notes n ON n.note_id = ta.note_id
                LEFT JOIN assets a ON a.id = ta.source_asset_id
                WHERE ta.note_id = ?
                  AND ta.source_message_id = ?
                  AND n.user_id = ?
                  AND n.status = 'ACTIVE'
                  AND (
                      ta.source_asset_id IS NULL
                      OR (a.id IS NOT NULL AND a.status = 'ACTIVE' AND a.purpose = 'TURN_ATTACHMENT'
                          AND a.note_id = ta.note_id AND a.user_id = ?)
                  )
                  AND ta.attachment_id IN (%s)
                """.formatted(placeholders);

        List<Object> params = new ArrayList<>(4 + byId.size());
        params.add(run.getNoteId());
        params.add(userMessageId);
        params.add(run.getUserId());
        params.add(run.getUserId());
        params.addAll(byId.keySet());

        List<AttachmentObject> rows = jdbc.query(
                sql,
                (rs, rowNum) -> {
                    long rawSize = rs.getLong("byte_size");
                    return new AttachmentObject(
                            rs.getObject("attachment_id", UUID.class),
                            rs.getString("object_key"),
                            rs.getString("sha256"),
                            rs.wasNull() ? null : rawSize);
                },
                params.toArray()
        );
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }

        Map<String, String> urls = new LinkedHashMap<>();
        for (AttachmentObject row : rows) {
            if (isExpired(deadline)) {
                break;
            }
            if (row.attachmentId() == null || row.objectKey() == null || row.objectKey().isBlank()) {
                continue;
            }
            AttachmentClaim claim = byId.get(row.attachmentId());
            if (claim == null) {
                continue;
            }
            if (claim.expectedSha256() != null && !claim.expectedSha256().equals(row.sha256())) {
                continue;
            }
            if (claim.expectedByteSize() != null
                    && (row.byteSize() == null || !claim.expectedByteSize().equals(row.byteSize()))) {
                continue;
            }
            urls.put(
                    row.attachmentId().toString(),
                    gcsService.generatePresignedReadUrl(row.objectKey(), ttlMinutes));
        }
        return urls;
    }

    private Map<String, String> resolveActiveNotePdfReadUrls(
            AiRun run, List<ActiveNotePdfClaim> claims, int ttlMinutes, Instant deadline) {
        Map<Long, ActiveNotePdfClaim> byId = new LinkedHashMap<>();
        for (ActiveNotePdfClaim claim : claims) {
            byId.put(claim.assetId(), claim);
        }
        String placeholders = String.join(", ", Collections.nCopies(byId.size(), "?"));
        String sql = """
                SELECT a.id, a.object_key, a.sha256, a.page_count
                FROM assets a
                JOIN notes n ON n.note_id = a.note_id
                WHERE a.note_id = ?
                  AND a.user_id = ?
                  AND a.status = 'ACTIVE'
                  AND a.purpose = 'NOTE_ASSET'
                  AND a.mime_type = 'application/pdf'
                  AND n.user_id = ?
                  AND n.status = 'ACTIVE'
                  AND a.id IN (%s)
                """.formatted(placeholders);

        List<Object> params = new ArrayList<>(3 + byId.size());
        params.add(run.getNoteId());
        params.add(run.getUserId());
        params.add(run.getUserId());
        params.addAll(byId.keySet());

        List<ActiveNotePdfObject> rows = jdbc.query(
                sql,
                (rs, rowNum) -> new ActiveNotePdfObject(
                        rs.getLong("id"),
                        rs.getString("object_key"),
                        rs.getString("sha256"),
                        (Integer) rs.getObject("page_count")),
                params.toArray()
        );
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }

        Map<String, String> urls = new LinkedHashMap<>();
        for (ActiveNotePdfObject row : rows) {
            if (isExpired(deadline)) {
                break;
            }
            if (row.objectKey() == null || row.objectKey().isBlank()) {
                continue;
            }
            ActiveNotePdfClaim claim = byId.get(row.assetId());
            if (claim == null) {
                continue;
            }
            if (claim.expectedSha256() != null && !claim.expectedSha256().equals(row.sha256())) {
                continue;
            }
            if (claim.expectedPageCount() != null
                    && (row.pageCount() == null || !claim.expectedPageCount().equals(row.pageCount()))) {
                continue;
            }
            urls.put(
                    String.valueOf(row.assetId()),
                    gcsService.generatePresignedReadUrl(row.objectKey(), ttlMinutes));
        }
        return urls;
    }

    private boolean isExpired(Instant deadline) {
        return deadline != null && !clock.instant().isBefore(deadline);
    }

    private int computeTtlMinutes(Instant deadline) {
        if (deadline == null) {
            return defaultTtlMinutes;
        }
        long remainingSeconds = Math.max(0L, Duration.between(clock.instant(), deadline).getSeconds());
        long minutes = Math.max(1L, (remainingSeconds + 59L) / 60L);
        return (int) Math.min(defaultTtlMinutes, minutes);
    }

    private static Long extractViewerAssetId(JsonNode snapshot) {
        JsonNode viewerNode = snapshot.get("viewer_context");
        if (!(viewerNode instanceof ObjectNode viewer)) {
            return null;
        }
        return parsePositiveAssetId(viewer.path("asset_id").asText(null));
    }

    private static List<AttachmentClaim> extractAttachmentClaims(JsonNode snapshot) {
        JsonNode attachmentsNode = snapshot.get("turn_attachments");
        if (!(attachmentsNode instanceof ArrayNode attachments) || attachments.isEmpty()) {
            return List.of();
        }
        Map<UUID, AttachmentClaim> claims = new LinkedHashMap<>();
        for (JsonNode entry : attachments) {
            String raw = entry.path("attachment_id").asText(null);
            if (raw == null || raw.isBlank()) {
                continue;
            }
            try {
                UUID id = UUID.fromString(raw.trim());
                String sha = entry.path("sha256").isTextual() ? entry.path("sha256").asText() : null;
                Long byteSize = entry.path("byte_size").isIntegralNumber() ? entry.path("byte_size").asLong() : null;
                claims.putIfAbsent(id, new AttachmentClaim(id, sha, byteSize));
            } catch (IllegalArgumentException ignored) {
                // 잘못된 UUID 문자열은 승인 목록에서 제외한다 (RunSnapshotCodec에서 fail-closed).
            }
        }
        return List.copyOf(claims.values());
    }

    private static List<ActiveNotePdfClaim> extractActiveNotePdfClaims(JsonNode snapshot) {
        JsonNode pdfsNode = snapshot.get("active_note_pdfs");
        if (!(pdfsNode instanceof ArrayNode pdfs) || pdfs.isEmpty()) {
            return List.of();
        }
        Map<Long, ActiveNotePdfClaim> claims = new LinkedHashMap<>();
        for (JsonNode entry : pdfs) {
            Long assetId = parsePositiveAssetId(entry.path("asset_id").asText(null));
            if (assetId == null) {
                continue;
            }
            String sha = entry.path("sha256").isTextual() ? entry.path("sha256").asText() : null;
            Integer pageCount = entry.path("page_count").isIntegralNumber()
                    ? entry.path("page_count").asInt()
                    : null;
            claims.putIfAbsent(assetId, new ActiveNotePdfClaim(assetId, sha, pageCount));
        }
        return List.copyOf(claims.values());
    }

    private static Long parsePositiveAssetId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record AttachmentObject(UUID attachmentId, String objectKey, String sha256, Long byteSize) {
    }

    private record ActiveNotePdfObject(long assetId, String objectKey, String sha256, Integer pageCount) {
    }
}
