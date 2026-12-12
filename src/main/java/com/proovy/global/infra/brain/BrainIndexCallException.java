package com.proovy.global.infra.brain;

/**
 * Brain {@code internal-index-v1} 호출 실패 예외.
 * URL·토큰·원시 응답 본문을 절대 담지 않고 안전한 정적 오류 분류만 노출한다.
 */
public class BrainIndexCallException extends RuntimeException {

    public enum Kind {
        REVOKED(false),
        STALE_LEASE(false),
        JOB_SCOPE_MISMATCH(false),
        INVALID_REQUEST(false),
        AUTH_REJECTED(false),
        REQUEST_TOO_LARGE(false),
        ASSET_READ_REJECTED(false),
        ASSET_READ_FAILED(true),
        UNAVAILABLE(true),
        TIMEOUT(true),
        CALLER_BUDGET_EXCEEDED(true),
        TRANSPORT_LOST(true),
        CREDENTIALS_UNAVAILABLE(true),
        MALFORMED_RESPONSE(false),
        UNEXPECTED_STATUS(false);

        private final boolean defaultRetryable;

        Kind(boolean defaultRetryable) {
            this.defaultRetryable = defaultRetryable;
        }

        public boolean defaultRetryable() {
            return defaultRetryable;
        }
    }

    private final Kind kind;
    private final Integer httpStatus;
    private final String reason;

    public BrainIndexCallException(Kind kind, Integer httpStatus, String reason) {
        super("brain index call failed: " + kind + (httpStatus != null ? " (HTTP " + httpStatus + ")" : "")
                + (reason != null ? " [" + reason + "]" : ""));
        this.kind = kind;
        this.httpStatus = httpStatus;
        this.reason = reason;
    }

    public static BrainIndexCallException of(Kind kind) {
        return new BrainIndexCallException(kind, null, null);
    }

    public static BrainIndexCallException of(Kind kind, int httpStatus, String reason) {
        return new BrainIndexCallException(kind, httpStatus, reason);
    }

    public Kind kind() {
        return kind;
    }

    public Integer httpStatus() {
        return httpStatus;
    }

    public String reason() {
        return reason;
    }

    public boolean isRetryable() {
        if (kind == Kind.ASSET_READ_REJECTED && "url_rejected".equals(reason)) {
            return true;
        }
        return kind.defaultRetryable();
    }

    public String safeErrorCode() {
        if (reason != null && !reason.isBlank()) {
            return kind.name() + ":" + reason;
        }
        return kind.name();
    }
}
