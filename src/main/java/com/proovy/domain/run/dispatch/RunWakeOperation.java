package com.proovy.domain.run.dispatch;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 영속 지연 wake 작업 유형. Cloud Tasks 본문에는 이 유형과 불투명 예약 ID·세대만 실린다.
 */
public enum RunWakeOperation {
    ADMIT_RUN("admit_run"),
    CANCEL_RUN("cancel_run");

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
        for (RunWakeOperation op : values()) {
            if (op.wireValue.equals(value) || op.name().equalsIgnoreCase(value)) {
                return op;
            }
        }
        throw new IllegalArgumentException("unknown wake operation: " + value);
    }
}
