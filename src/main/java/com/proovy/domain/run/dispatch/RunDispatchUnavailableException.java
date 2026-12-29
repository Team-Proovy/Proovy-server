package com.proovy.domain.run.dispatch;

/**
 * 사전 커밋 wake 생존을 양의 증거로 확보하지 못했을 때(큐 장애·모호한 응답 미해소·세대 한도 초과) 던진다.
 * 호출자는 어떠한 차감·run 커밋도 수행하지 않으며 HTTP 503(재시도 가능)으로 응답한다.
 */
public class RunDispatchUnavailableException extends RuntimeException {

    private final long retryAfterSeconds;

    public RunDispatchUnavailableException(String message) {
        this(message, 2L);
    }

    public RunDispatchUnavailableException(String message, long retryAfterSeconds) {
        super(message, null, false, false);
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
