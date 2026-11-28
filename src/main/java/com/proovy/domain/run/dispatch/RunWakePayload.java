package com.proovy.domain.run.dispatch;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Objects;
import java.util.UUID;

/**
 * Cloud Tasks에 실리는 불투명(opaque) wake 본문 계약(Plan Rev 2 §3.2).
 * 사용자 질문 텍스트·첨부·JWT·권한·노트 ID를 절대 담지 않으며, worker는 DB 예약 행에서만 실제 권한·상태를 읽는다.
 *
 * @param reservationId 사전 예약 식별자
 * @param runId         선택적 불투명 run 식별자(상관 추적용, 실제 권위는 DB 예약 행)
 * @param operation     작업 유형(EXECUTE_RUN | CANCEL_FINALIZE; 구 별칭 admit_run | cancel_run 수신 호환)
 * @param generation    단조 증가 세대(닫힌 태스크 이름·tombstone 재사용 차단)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RunWakePayload(
        UUID reservationId,
        UUID runId,
        RunWakeOperation operation,
        int generation) {

    public RunWakePayload(UUID reservationId, RunWakeOperation operation, int generation) {
        this(reservationId, null, operation, generation);
    }

    public RunWakePayload {
        Objects.requireNonNull(reservationId, "reservationId");
        Objects.requireNonNull(operation, "operation");
        if (generation < 1) {
            throw new IllegalArgumentException("generation must be >= 1");
        }
    }
}
