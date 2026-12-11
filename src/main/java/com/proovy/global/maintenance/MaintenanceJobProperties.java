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

    /** 단일 유지보수 Job 실행의 전체 상한 시간 예산(ms). Cloud Run Job 300s 상한 내 안전 여유 확보. */
    private long totalTimeBudgetMs = 240_000L;

    private int runtimeCleanupBatchSize = 100;
    private long runtimeCleanupTimeBudgetMs = 30_000L;

    /** Note Asset PDF 색인 revoke outbox 1회 실행당 최대 처리 건수. */
    private int assetIndexRevokeBatchSize = 20;

    /** Note Asset PDF 색인 revoke outbox 단계 시간 예산(ms). */
    private long assetIndexRevokeTimeBudgetMs = 15_000L;

    /** Note Asset PDF 색인 배치 1회 실행당 최대 배치 처리 수(zero-scale 영속 폴백). */
    private int assetIndexMaxBatches = 4;

    /** Note Asset PDF 색인 배치 단계 시간 예산(ms). Brain 90s 기본/120s 상한 배치 1건 이상 + 커밋 여유. */
    private long assetIndexTimeBudgetMs = 135_000L;

    /** 새 색인 배치를 시작하기 위한 최소 잔여 예산(ms). 미만이면 재시도 횟수 소모 없이 이월한다. */
    private long assetIndexMinBatchStartBudgetMs = 125_000L;

    /** Brain 배치 응답 직후 DB 진행 기록·lease 반납을 위해 단계 마감 전 유보하는 시간(ms). */
    private long assetIndexCommitReserveMs = 5_000L;

    /** 스토리지 하위 정리(만료 PENDING·FAILED·staging·outbox) 배치당 최대 행 수. */
    private int storageBatchSize = 100;

    /** 고아 GCS 대조 1회 실행당 최대 스캔 페이지 수. */
    private int reconcileMaxPages = 10;

    /** 스토리지 정리 및 고아 GCS 대조 단계 전체 시간 예산(ms). */
    private long reconcileTimeBudgetMs = 30_000L;

    /** OCR 타임아웃 배치당 최대 처리 건수. */
    private int ocrBatchSize = 100;

    /** OCR 타임아웃 스윕 시간 예산(ms). */
    private long ocrTimeBudgetMs = 15_000L;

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

    /** V12 run_dispatch_reservations CLOSED 행 최소 보존 시간(시간). */
    private long reservationClosedRetentionHours = 24L;

    /** V12 run_dispatch_reservations COMMITTED(종결 run) 행 최소 보존 시간(시간). */
    private long reservationCommittedRetentionHours = 24L;

    /** V12 예약 메타데이터 정리 배치당 최대 삭제 행 수. */
    private int reservationRetentionBatchSize = 200;

    /** V12 예약 메타데이터 정리 1회 실행당 최대 배치 수. */
    private int reservationRetentionMaxBatches = 10;

    /** V12 예약 메타데이터 정리 시간 예산(ms). */
    private long reservationRetentionTimeBudgetMs = 15_000L;

    /** ApplicationReadyEvent 시 Spring ApplicationContext를 자동 종료할지 여부. */
    private boolean autoCloseContext = true;

    /** 컨텍스트 종료 직후 JVM에 exit code를 전달하며 즉시 종료할지 여부 (테스트에서는 false). */
    private boolean exitJvmOnComplete = true;
}
