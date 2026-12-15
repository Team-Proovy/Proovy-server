package com.proovy.domain.asset.index;

import com.proovy.global.infra.brain.BrainIndexWire;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code proovy.index.*} — Note Asset PDF 색인 job 및 전용 워커 설정.
 * 풀이 실행 슬롯({@code proovy.run.coordinator.*})과 완전히 분리된다.
 * <p>
 * 운영 타임아웃 순서 제약: {@code batch-timeout}(기본 180s)은 Brain 스캔 배치 마감(기본 120s)보다
 * 충분히 커야 Brain이 마감 직전에 반환하는 부분 완료 응답을 클라이언트가 조기 끊김 없이 수신할 수 있다.
 * 첫 미확인 배치는 {@code scan-batch-size}(기본 5쪽) 이하로 시작하고 텍스트 확인 후에만 {@code text-batch-size}로 가속한다.
 */
@ConfigurationProperties(prefix = "proovy.index")
public record AssetIndexProperties(
        @DefaultValue("pdf-index-v1") String extractionVersion,
        @DefaultValue("false") boolean workerEnabled,
        @DefaultValue("2") int maxConcurrentJobs,
        @DefaultValue("20") int textBatchSize,
        @DefaultValue("5") int scanBatchSize,
        @DefaultValue("90s") Duration leaseTtl,
        @DefaultValue("180s") Duration batchTimeout,
        @DefaultValue("2s") Duration pollInterval,
        @DefaultValue("5") int grantTtlMinutes,
        @DefaultValue("3") int maxBatchRetries,
        @DefaultValue("5s") Duration retryBackoff,
        @DefaultValue("10") int revokeMaxAttempts,
        @DefaultValue("5s") Duration revokeRetryBackoff,
        @DefaultValue("5m") Duration revokeMaxBackoff,
        @DefaultValue("45s") Duration revokeLeaseTtl,
        @DefaultValue("5s") Duration revokePollInterval,
        @DefaultValue("true") boolean revokeRecoveryEnabled) {

    /** 운영 기본 Server 배치 HTTP 타임아웃(Brain 120s 스캔 마감 대비 60s 여유). */
    public static final Duration DEFAULT_BATCH_TIMEOUT = Duration.ofSeconds(180);

    public AssetIndexProperties {
        if (extractionVersion == null || !extractionVersion.matches("^[A-Za-z0-9._-]{1,64}$")) {
            throw new IllegalArgumentException("proovy.index.extraction-version must match ^[A-Za-z0-9._-]{1,64}$");
        }
        if (maxConcurrentJobs < 1) {
            throw new IllegalArgumentException("proovy.index.max-concurrent-jobs must be >= 1");
        }
        if (textBatchSize < 1 || textBatchSize > BrainIndexWire.MAX_BATCH_PAGES) {
            throw new IllegalArgumentException("proovy.index.text-batch-size must be within 1.."
                    + BrainIndexWire.MAX_BATCH_PAGES);
        }
        if (scanBatchSize < 1 || scanBatchSize > BrainIndexWire.MAX_BATCH_PAGES) {
            throw new IllegalArgumentException("proovy.index.scan-batch-size must be within 1.."
                    + BrainIndexWire.MAX_BATCH_PAGES);
        }
        requirePositive(leaseTtl, "lease-ttl");
        requirePositive(batchTimeout, "batch-timeout");
        requirePositive(pollInterval, "poll-interval");
        if (grantTtlMinutes < 1) {
            throw new IllegalArgumentException("proovy.index.grant-ttl-minutes must be >= 1");
        }
        if (maxBatchRetries < 0) {
            throw new IllegalArgumentException("proovy.index.max-batch-retries must be >= 0");
        }
        requirePositive(retryBackoff, "retry-backoff");
        if (revokeMaxAttempts < 1) {
            throw new IllegalArgumentException("proovy.index.revoke-max-attempts must be >= 1");
        }
        requirePositive(revokeRetryBackoff, "revoke-retry-backoff");
        requirePositive(revokeMaxBackoff, "revoke-max-backoff");
        requirePositive(revokeLeaseTtl, "revoke-lease-ttl");
        requirePositive(revokePollInterval, "revoke-poll-interval");
    }

    public static AssetIndexProperties defaults() {
        return new AssetIndexProperties(
                "pdf-index-v1",
                false,
                2,
                20,
                5,
                Duration.ofSeconds(90),
                DEFAULT_BATCH_TIMEOUT,
                Duration.ofSeconds(2),
                5,
                3,
                Duration.ofSeconds(5),
                10,
                Duration.ofSeconds(5),
                Duration.ofMinutes(5),
                Duration.ofSeconds(45),
                Duration.ofSeconds(5),
                true);
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("proovy.index." + name + " must be positive");
        }
    }
}
