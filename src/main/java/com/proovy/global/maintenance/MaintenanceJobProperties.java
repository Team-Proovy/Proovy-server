package com.proovy.global.maintenance;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 종료형 유지보수 Cloud Run Job({@code maintenance-job} 프로파일)의 bounded 실행 예산 및 종료 동작 설정.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "proovy.maintenance.job")
public class MaintenanceJobProperties {

    private boolean enabled = false;

    /** 단일 유지보수 Job 실행의 전체 상한 시간 예산(ms). */
    private long totalTimeBudgetMs = 120_000L;

    /** 고아 GCS 대조 1회 실행당 최대 스캔 페이지 수. */
    private int reconcileMaxPages = 10;

    /** 고아 GCS 대조 시간 예산(ms). */
    private long reconcileTimeBudgetMs = 30_000L;

    /** 영속 비동기 PDF 썸네일 재개 1회 실행당 최대 처리 건수. */
    private int thumbnailMaxJobs = 20;

    /** 영속 비동기 PDF 썸네일 재개 시간 예산(ms). */
    private long thumbnailTimeBudgetMs = 30_000L;

    /** 구독 전환·자동 갱신 각 단계 시간 예산(ms). */
    private long subscriptionTimeBudgetMs = 20_000L;

    /** 구독 전환·자동 갱신 각 단계 최대 배치 수. */
    private int subscriptionMaxBatches = 10;

    /** 일일 크레딧 잔여 만료 안전 스윕 시간 예산(ms). */
    private long dailyCreditSweepTimeBudgetMs = 15_000L;

    /** ApplicationReadyEvent 시 Spring ApplicationContext를 자동 종료할지 여부. */
    private boolean autoCloseContext = true;

    /** 컨텍스트 종료 직후 JVM에 exit code를 전달하며 즉시 종료할지 여부 (테스트에서는 false). */
    private boolean exitJvmOnComplete = true;
}
