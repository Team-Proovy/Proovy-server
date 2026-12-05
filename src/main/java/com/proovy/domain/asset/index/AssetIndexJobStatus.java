package com.proovy.domain.asset.index;

import com.proovy.domain.run.brain.NoteAssetIndexStatus;

/**
 * 영속 {@code asset_index_jobs.status} 상태.
 */
public enum AssetIndexJobStatus {
    PENDING,
    RUNNING,
    READY,
    READY_WITH_LIMITATIONS,
    FAILED,
    CANCELED;

    public boolean isTerminal() {
        return this == READY
                || this == READY_WITH_LIMITATIONS
                || this == FAILED
                || this == CANCELED;
    }

    public boolean isActive() {
        return this == PENDING || this == RUNNING;
    }

    /** 공개 API 및 internal-run-v1 {@link NoteAssetIndexStatus} 매핑. */
    public NoteAssetIndexStatus toPublicStatus() {
        return switch (this) {
            case PENDING, RUNNING -> NoteAssetIndexStatus.INDEXING;
            case READY -> NoteAssetIndexStatus.READY;
            case READY_WITH_LIMITATIONS -> NoteAssetIndexStatus.READY_WITH_LIMITATIONS;
            case FAILED -> NoteAssetIndexStatus.FAILED;
            case CANCELED -> NoteAssetIndexStatus.NOT_INDEXED;
        };
    }

    public static AssetIndexJobStatus fromDb(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return AssetIndexJobStatus.valueOf(raw.trim());
    }
}
