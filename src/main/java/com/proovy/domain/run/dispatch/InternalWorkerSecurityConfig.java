package com.proovy.domain.run.dispatch;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * {@code /internal/v1/worker/**} 전용 보안 체인(우선순위 1).
 * 사용자 JWT 체인과 완전히 분리되어 OIDC 검증기만 신뢰하며, {@code cloud-tasks} 모드가 꺼져 있으면
 * 검증기 부재로 모든 요청을 403 fail-closed 차단한다.
 */
@Configuration
public class InternalWorkerSecurityConfig {

    @Bean
    @Order(1)
    public SecurityFilterChain internalWorkerSecurityFilterChain(
            HttpSecurity http,
            ObjectProvider<InternalOidcTokenVerifier> verifierProvider) throws Exception {
        InternalOidcAuthFilter filter = new InternalOidcAuthFilter(verifierProvider.getIfAvailable());
        return http
                .securityMatcher("/internal/v1/worker/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().hasAuthority("ROLE_INTERNAL_WORKER"))
                .addFilterBefore(filter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
