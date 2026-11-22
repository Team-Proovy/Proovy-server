package com.proovy.domain.asset.entity;

/**
 * 업로드 자산의 용도 구분.
 * <ul>
 *   <li>{@link #NOTE_ASSET}: 좌측 노트 보관함 업로드 (보관함 목록 노출, 512MB 노트 용량 산정, 색인 대상)</li>
 *   <li>{@link #TURN_ATTACHMENT}: 채팅창 턴 첨부 (보관함 미노출, 512MB 노트 용량 제외, 색인 비대상)</li>
 * </ul>
 */
public enum AssetPurpose {
    NOTE_ASSET,
    TURN_ATTACHMENT
}
