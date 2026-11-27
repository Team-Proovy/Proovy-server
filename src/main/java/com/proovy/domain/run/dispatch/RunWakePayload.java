package com.proovy.domain.run.dispatch;

import java.util.Objects;
import java.util.UUID;

/**
 * Cloud Tasks에 실리는 불투명(opaque) wake 본문 계약.
 * 사용자 질문 텍스트·첨부·JWT·권한·노트 ID를 절대 담지 않으며, worker는 DB 예약 행에서만 실제 run과 상태를 읽는다.
 *
 * @param reservationId 사전 예약 식별자
 * @param operation     작업 유형(ADMIT_RUN | CANCEL_RUN)
 * @param generation    단조 증가 세대(닫힌 태스크 이름·tombstone 재사용 차단)
 */
public record RunWakePayload(
        UUID reservationId,
        RunWakeOperation operation,
        int generation) {

    public RunWakePayload {
        Objects.requireNonNull(reservationId, "reservationId");
        Objects.requireNonNull(operation, "operation");
        if (generation < 1) {
            throw new IllegalArgumentException("generation must be >= 1");
        }
    }
}
