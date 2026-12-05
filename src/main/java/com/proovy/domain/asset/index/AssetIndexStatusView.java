package com.proovy.domain.asset.index;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.run.brain.NoteAssetIndexStatus;

/**
 * 공개 자산 조회 API에 노출하는 색인 상태 요약.
 * {@code NOTE_ASSET} PDF가 아니면 {@code null}을 반환한다.
 */
public record AssetIndexStatusView(
        NoteAssetIndexStatus indexStatus,
        Integer indexedPages,
        Integer totalPages) {

    public static boolean isIndexableNotePdf(Asset asset) {
        return asset != null
                && asset.getPurpose() == AssetPurpose.NOTE_ASSET
                && "application/pdf".equals(asset.getMimeType());
    }

    public static AssetIndexStatusView resolveForAsset(Asset asset, AssetIndexStatusView fromJob) {
        if (!isIndexableNotePdf(asset)) {
            return null;
        }
        if (fromJob != null) {
            return fromJob;
        }
        return new AssetIndexStatusView(NoteAssetIndexStatus.NOT_INDEXED, 0, asset.getPageCount());
    }

    public String statusWireValue() {
        return indexStatus != null ? indexStatus.wireValue() : null;
    }
}
