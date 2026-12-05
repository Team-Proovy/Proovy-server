package com.proovy.domain.asset.index;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * 삭제된 Note Asset PDF에 대한 Brain {@code POST /internal/v1/index/revoke} 멱등 전달용 영속 outbox.
 */
@Repository
public class AssetIndexRevokeOutboxStore {

    public record RevokeOutboxEntry(
            long id,
            long noteId,
            long assetId,
            UUID jobId,
            String reason,
            String status,
            int attemptCount) {
    }

    private static final RowMapper<RevokeOutboxEntry> ROW_MAPPER = AssetIndexRevokeOutboxStore::mapRow;

    private final JdbcTemplate jdbc;

    public AssetIndexRevokeOutboxStore(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    public long enqueueInCurrentTx(long noteId, long assetId, UUID jobId, String reason) {
        String safeReason = (reason == null || reason.isBlank()) ? "asset_deleted" : reason;
        Long id = jdbc.queryForObject("""
                INSERT INTO asset_index_revoke_outbox (note_id, asset_id, job_id, reason, status, next_attempt_at)
                VALUES (?, ?, ?, ?, 'PENDING', now())
                RETURNING id
                """, Long.class, noteId, assetId, jobId, safeReason);
        return id != null ? id : 0L;
    }

    public List<RevokeOutboxEntry> findDuePending(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return jdbc.query("""
                SELECT id, note_id, asset_id, job_id, reason, status, attempt_count
                FROM asset_index_revoke_outbox
                WHERE status = 'PENDING'
                  AND next_attempt_at <= now()
                ORDER BY next_attempt_at, id
                LIMIT ?
                """, ROW_MAPPER, limit);
    }

    public List<RevokeOutboxEntry> findPendingByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", java.util.Collections.nCopies(ids.size(), "?"));
        return jdbc.query("""
                SELECT id, note_id, asset_id, job_id, reason, status, attempt_count
                FROM asset_index_revoke_outbox
                WHERE id IN (%s)
                  AND status = 'PENDING'
                ORDER BY id
                """.formatted(placeholders), ROW_MAPPER, ids.toArray());
    }

    public void markCompleted(long id) {
        jdbc.update("""
                UPDATE asset_index_revoke_outbox
                SET status = 'COMPLETED',
                    completed_at = now(),
                    last_error = NULL,
                    updated_at = now()
                WHERE id = ?
                  AND status = 'PENDING'
                """, id);
    }

    public void recordFailure(long id, String errorCode, Duration backoff, int maxAttempts) {
        jdbc.update("""
                UPDATE asset_index_revoke_outbox
                SET status = CASE WHEN attempt_count + 1 >= ? THEN 'FAILED' ELSE 'PENDING' END,
                    attempt_count = attempt_count + 1,
                    next_attempt_at = now() + make_interval(secs => ?),
                    last_error = ?,
                    updated_at = now()
                WHERE id = ?
                  AND status = 'PENDING'
                """,
                Math.max(1, maxAttempts),
                Math.max(0.001d, backoff.toMillis() / 1000.0d),
                truncateError(errorCode),
                id);
    }

    private static RevokeOutboxEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new RevokeOutboxEntry(
                rs.getLong("id"),
                rs.getLong("note_id"),
                rs.getLong("asset_id"),
                rs.getObject("job_id", UUID.class),
                rs.getString("reason"),
                rs.getString("status"),
                rs.getInt("attempt_count"));
    }

    private static String truncateError(String error) {
        if (error == null || error.isBlank()) {
            return null;
        }
        String trimmed = error.trim();
        return trimmed.length() <= 128 ? trimmed : trimmed.substring(0, 128);
    }
}
