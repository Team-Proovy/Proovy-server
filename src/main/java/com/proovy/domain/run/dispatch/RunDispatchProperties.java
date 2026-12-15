package com.proovy.domain.run.dispatch;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code proovy.run.dispatch.*} — Zero-Scale 영속 실행 디스패치 설정(task 2.38).
 * 기본값은 {@code local-poll}로 기존 로컬 개발·테스트와 100% 호환된다.
 * {@code cloud-tasks} 모드에서는 주기적 DB 폴링을 끄고 사전 커밋 지연 wake 예약 + 인증된 HTTP worker로 동작한다.
 */
@ConfigurationProperties(prefix = "proovy.run.dispatch")
public record RunDispatchProperties(
        @DefaultValue("local-poll") DispatchMode mode,
        String queuePath,
        @DefaultValue("https://cloudtasks.googleapis.com") URI apiBaseUrl,
        URI workerTargetUrl,
        String workerAudience,
        String allowedServiceAccountEmail,
        String repairAllowedServiceAccountEmail,
        @DefaultValue("oidc") WorkerAuthMode authMode,
        String sharedToken,
        String repairSharedToken,
        @DefaultValue("6s") Duration initialWakeDelay,
        @DefaultValue("4s") Duration cancelWakeDelay,
        @DefaultValue("20s") Duration commitWindow,
        @DefaultValue("5") int maxGenerations,
        @DefaultValue("4") int maxOpenReservationsPerUser,
        @DefaultValue("3s") Duration queueRequestTimeout,
        @DefaultValue("300s") Duration taskDispatchDeadline) {

    public enum DispatchMode {
        /** 기존 단일 인스턴스 주기 폴링(로컬 개발·기존 테스트 호환). */
        LOCAL_POLL,
        /** Zero-Scale 사전 커밋 지연 Cloud Tasks wake 예약 + 인증된 HTTP worker. */
        CLOUD_TASKS
    }

    public enum WorkerAuthMode {
        /** 운영 필수: Google OIDC ID token 서명·iss·exp·aud·email·email_verified 검증. */
        OIDC,
        /** 로컬/테스트 전용 shared token 검증(prod 프로파일 기동 차단). */
        SHARED_TOKEN
    }

    private static final String PREFIX = "proovy.run.dispatch.";

    public RunDispatchProperties {
        if (mode == null) {
            mode = DispatchMode.LOCAL_POLL;
        }
        if (authMode == null) {
            authMode = WorkerAuthMode.OIDC;
        }
        if (apiBaseUrl == null || !apiBaseUrl.isAbsolute()
                || !("https".equals(apiBaseUrl.getScheme()) || "http".equals(apiBaseUrl.getScheme()))) {
            throw new IllegalArgumentException(PREFIX + "api-base-url must be an absolute http(s) URL");
        }
        if (workerTargetUrl != null && (!workerTargetUrl.isAbsolute()
                || !("https".equals(workerTargetUrl.getScheme()) || "http".equals(workerTargetUrl.getScheme())))) {
            throw new IllegalArgumentException(PREFIX + "worker-target-url must be an absolute http(s) URL");
        }
        requireNotNegative(initialWakeDelay, "initial-wake-delay");
        requireNotNegative(cancelWakeDelay, "cancel-wake-delay");
        requirePositive(commitWindow, "commit-window");
        requirePositive(queueRequestTimeout, "queue-request-timeout");
        requirePositive(taskDispatchDeadline, "task-dispatch-deadline");
        if (maxGenerations < 1 || maxGenerations > 20) {
            throw new IllegalArgumentException(PREFIX + "max-generations must be within 1..20");
        }
        if (maxOpenReservationsPerUser < 1 || maxOpenReservationsPerUser > 32) {
            throw new IllegalArgumentException(PREFIX + "max-open-reservations-per-user must be within 1..32");
        }
    }

    public boolean isCloudTasks() {
        return mode == DispatchMode.CLOUD_TASKS;
    }

    @Override
    public String toString() {
        return "RunDispatchProperties[mode=" + mode + ", queuePath=" + queuePath
                + ", workerTargetUrl=" + workerTargetUrl + ", workerAudience=" + workerAudience
                + ", allowedServiceAccountEmail=" + allowedServiceAccountEmail
                + ", repairAllowedServiceAccountEmail=" + repairAllowedServiceAccountEmail
                + ", authMode=" + authMode
                + ", sharedToken=" + (sharedToken == null || sharedToken.isBlank() ? "absent" : "<redacted>")
                + ", repairSharedToken=" + (repairSharedToken == null || repairSharedToken.isBlank() ? "absent" : "<redacted>")
                + ", initialWakeDelay=" + initialWakeDelay + ", cancelWakeDelay=" + cancelWakeDelay
                + ", commitWindow=" + commitWindow + ", maxGenerations=" + maxGenerations + "]";
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(PREFIX + name + " must be positive");
        }
    }

    private static void requireNotNegative(Duration value, String name) {
        if (value == null || value.isNegative()) {
            throw new IllegalArgumentException(PREFIX + name + " must not be negative");
        }
    }
}
