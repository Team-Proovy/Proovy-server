package com.proovy.global.maintenance;

import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnNotWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * {@code spring.main.web-application-type=none} 비웹 실행(유지보수 Job 등)을 위한 격리 구성.
 * 웹 전용 자동구성이 비활성화된 상태에서 애플리케이션 컴포넌트 스캔이 오류 없이 기동되도록 보조한다.
 */
@Configuration
@ConditionalOnNotWebApplication
public class MaintenanceJobConfiguration {

    @Bean
    @ConditionalOnMissingBean(SpringDocConfigProperties.class)
    public SpringDocConfigProperties nonWebSpringDocConfigProperties() {
        return new SpringDocConfigProperties();
    }
}
