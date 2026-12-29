package com.proovy.domain.run.dispatch;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.lang.Nullable;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * {@code /internal/v1/worker/**} 전용 보안 체인(우선순위 1).
 * 사용자 JWT 체인과 완전히 분리되며, 일반 Cloud Tasks 실행/취소 워커({@code ROLE_INTERNAL_WORKER})와
 * 운영자 복구 경로({@code /runs/repair}, {@code ROLE_INTERNAL_REPAIR})를 별도 권한으로 격리한다.
 */
@Configuration
@ConditionalOnWebApplication
public class InternalWorkerSecurityConfig {

    @Bean
    @Order(1)
    public SecurityFilterChain internalWorkerSecurityFilterChain(
            HttpSecurity http,
            @Nullable @Qualifier("internalOidcTokenVerifier") InternalOidcTokenVerifier workerVerifier,
            @Nullable @Qualifier("internalRepairOidcTokenVerifier") InternalOidcTokenVerifier repairVerifier)
            throws Exception {
        InternalOidcAuthFilter filter = new InternalOidcAuthFilter(workerVerifier, repairVerifier);
        return http
                .securityMatcher("/internal/v1/worker/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/internal/v1/worker/runs/repair").hasAuthority("ROLE_INTERNAL_REPAIR")
                        .requestMatchers(
                                "/internal/v1/worker/runs/execute",
                                "/internal/v1/worker/runs/cancel-finalize",
                                "/internal/v1/worker/wakes")
                        .hasAuthority("ROLE_INTERNAL_WORKER")
                        .anyRequest().denyAll())
                .addFilterBefore(filter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
