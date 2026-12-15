package com.proovy.global.maintenance;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * {@code maintenance-job} 프로파일 및 {@code proovy.maintenance.job.enabled=true} 조건에서
 * {@link MaintenanceJobRunner} 실행이 완료된 직후 Spring 컨텍스트(DB 풀·executor 등)를 정상 정리하고
 * 즉시 프로세스 종료 코드({@code Exit 0/1})를 반환한다.
 */
@Slf4j
@Component
@Profile("maintenance-job")
@ConditionalOnProperty(
        prefix = "proovy.maintenance.job",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false)
@RequiredArgsConstructor
public class MaintenanceJobExitCoordinator implements ApplicationListener<ApplicationReadyEvent> {

    private final ConfigurableApplicationContext applicationContext;
    private final MaintenanceJobRunner maintenanceJobRunner;
    private final MaintenanceJobProperties properties;

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!properties.isAutoCloseContext()) {
            log.debug("[MaintenanceJob] auto-close-context=false 이므로 컨텍스트를 유지합니다.");
            return;
        }
        int exitCode = SpringApplication.exit(applicationContext, maintenanceJobRunner);
        log.info("[MaintenanceJob] 컨텍스트 정상 종료 완료 - exitCode={}", exitCode);
        if (properties.isExitJvmOnComplete()) {
            System.exit(exitCode);
        }
    }
}
