package com.proovy.domain.asset.dto.response;

import com.proovy.domain.asset.entity.AssetPurpose;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

@Getter
@Builder
public class UploadUrlResponse {

    private Long assetId;
    private String uploadUrl;
    private LocalDateTime expiresAt;
    private String purpose;

    public static UploadUrlResponse of(Long assetId, String uploadUrl, LocalDateTime expiresAt) {
        return of(assetId, uploadUrl, expiresAt, AssetPurpose.NOTE_ASSET);
    }

    public static UploadUrlResponse of(Long assetId, String uploadUrl, LocalDateTime expiresAt, AssetPurpose purpose) {
        return UploadUrlResponse.builder()
                .assetId(assetId)
                .uploadUrl(uploadUrl)
                .expiresAt(expiresAt)
                .purpose((purpose != null ? purpose : AssetPurpose.NOTE_ASSET).name())
                .build();
    }
}
