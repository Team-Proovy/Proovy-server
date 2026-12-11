package com.proovy.domain.run.brain;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * internal-run-v1 활성 Note Asset PDF 색인 상태.
 * <p>
 * 2.25 색인 job 도입 전에는 {@code assets.ocr_status}를 매핑하고, 도입 후에는 {@code index_status}를 그대로 실어 보낸다.
 */
public enum NoteAssetIndexStatus {

    NOT_INDEXED("NOT_INDEXED"),
    INDEXING("INDEXING"),
    READY("READY"),
    READY_WITH_LIMITATIONS("READY_WITH_LIMITATIONS"),
    FAILED("FAILED");

    private final String wireValue;

    NoteAssetIndexStatus(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }
}
