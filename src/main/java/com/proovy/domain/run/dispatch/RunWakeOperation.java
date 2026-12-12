package com.proovy.domain.run.dispatch;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 영속 지연 wake 작업 유형. Cloud Tasks 본문에는 이 유형과 불투명 예약 ID·세대만 실린다.
 */
public enum RunWakeOperation {
    ADMIT_RUN("EXECUTE_RUN"),
    CANCEL_RUN("CANCEL_FINALIZE");

    private final String wireValue;

    RunWakeOperation(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    @JsonCreator
    public static RunWakeOperation fromWire(String value) {
        if (value == null) {
            throw new IllegalArgumentException("operation is required");
        }
        String normalized = value.trim().toLowerCase();
        return switch (normalized) {
            case "admit_run", "execute_run" -> ADMIT_RUN;
            case "cancel_run", "cancel_finalize" -> CANCEL_RUN;
            default -> throw new IllegalArgumentException("unknown wake operation: " + value);
        };
    }

    public String workerPath() {
        return this == ADMIT_RUN
                ? "/internal/v1/worker/runs/execute"
                : "/internal/v1/worker/runs/cancel-finalize";
    }
}
