package com.proovy.domain.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.proovy.domain.auth.dto.request.NaverLoginRequest;
import com.proovy.domain.auth.provider.KakaoOAuthClient;
import com.proovy.domain.auth.provider.NaverOAuthClient;
import com.proovy.domain.auth.repository.NaverStateRepository;
import com.proovy.domain.auth.repository.RefreshTokenRepository;
import com.proovy.domain.auth.service.AccessTokenBlacklistService;
import com.proovy.domain.auth.service.AuthService;
import com.proovy.domain.auth.service.JwtTokenProvider;
import com.proovy.domain.credit.service.CreditBalanceService;
import com.proovy.domain.user.repository.UserRepository;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.brain.BrainClientProperties;
import com.proovy.global.response.ErrorCode;
import com.proovy.global.security.CorsProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * Task 2.31: staging 환경처럼 카카오만 설정되고 네이버 OAuth가 미설정/비활성화된 상태에서도
 * Server가 정상 기동하며, prod profile의 Brain id-token/CORS/Redis TLS 설정이 올바르게 바인딩되는지 검증한다.
 */
class StagingKakaoOnlyStartupTest {

    @Configuration
    @EnableConfigurationProperties({CorsProperties.class, BrainClientProperties.class})
    static class StagingAuthTestConfig {
        @Bean
        WebClient webClient() {
            return WebClient.builder().build();
        }

        @Bean
        KakaoOAuthClient kakaoOAuthClient(WebClient webClient) {
            return new KakaoOAuthClient(webClient);
        }

        @Bean
        NaverOAuthClient naverOAuthClient(WebClient webClient) {
            return new NaverOAuthClient(webClient);
        }

        @Bean
        NaverStateRepository naverStateRepository() {
            return mock(NaverStateRepository.class);
        }

        @Bean
        AuthService authService(
                KakaoOAuthClient kakaoClient,
                NaverOAuthClient naverClient,
                NaverStateRepository naverStateRepository) {
            return new AuthService(
                    kakaoClient,
                    naverClient,
                    naverStateRepository,
                    mock(UserRepository.class),
                    mock(JwtTokenProvider.class),
                    mock(RefreshTokenRepository.class),
                    mock(AccessTokenBlacklistService.class),
                    mock(StringRedisTemplate.class),
                    mock(CreditBalanceService.class));
        }
    }

    private final ApplicationContextRunner context = new ApplicationContextRunner(() -> {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        ctx.setEnvironment(environment);
        return ctx;
    })
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(StagingAuthTestConfig.class);

    @Test
    @DisplayName("카카오만 설정된 staging 환경(prod profile, Naver 미설정)으로 정상 기동하고 네이버 호출은 AUTH4003으로 차단한다")
    void startsWithKakaoOnlyAndDisablesNaverCleanly() {
        String stagingOrigin = "https://proovy-staging-example.web.app";
        String brainUrl = "https://proovy-brain-api-000000000001.asia-northeast3.run.app";

        context.withPropertyValues(
                        "spring.profiles.active=prod",
                        "KAKAO_CLIENT_ID=staging-kakao-id",
                        "KAKAO_CLIENT_SECRET=staging-kakao-secret",
                        "KAKAO_REDIRECT_URI=" + stagingOrigin + "/oauth/kakao/callback",
                        "OAUTH_KAKAO_ENABLED=true",
                        "OAUTH_NAVER_ENABLED=false",
                        "CORS_ALLOWED_ORIGIN=" + stagingOrigin,
                        "BRAIN_BASE_URL=" + brainUrl,
                        "BRAIN_ID_TOKEN_AUDIENCE=" + brainUrl,
                        "PROOVY_API_BASE_URL=https://proovy-server-api-000000000001.asia-northeast3.run.app",
                        "GCS_PROJECT_ID=proovy-staging-example")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(KakaoOAuthClient.class);

                    NaverOAuthClient naverClient = ctx.getBean(NaverOAuthClient.class);
                    assertThat(naverClient.isEnabled()).isFalse();

                    AuthService authService = ctx.getBean(AuthService.class);
                    assertThatThrownBy(authService::generateNaverAuthUrl)
                            .isInstanceOf(BusinessException.class)
                            .extracting("errorCode")
                            .isEqualTo(ErrorCode.AUTH4003);
                    assertThatThrownBy(() -> authService.naverLogin(new NaverLoginRequest("code")))
                            .isInstanceOf(BusinessException.class)
                            .extracting("errorCode")
                            .isEqualTo(ErrorCode.AUTH4003);

                    verifyNoInteractions(ctx.getBean(NaverStateRepository.class));

                    CorsProperties cors = ctx.getBean(CorsProperties.class);
                    assertThat(cors.allowedOriginPatterns()).containsExactly(stagingOrigin);

                    BrainClientProperties brain = ctx.getBean(BrainClientProperties.class);
                    assertThat(brain.baseUrl()).hasToString(brainUrl);
                    assertThat(brain.auth().mode()).isEqualTo(BrainClientProperties.AuthMode.ID_TOKEN);
                    assertThat(brain.auth().audience()).isEqualTo(brainUrl);

                    assertThat(ctx.getEnvironment().getProperty("spring.data.redis.ssl.enabled", Boolean.class))
                            .isTrue();
                    assertThat(ctx.getEnvironment().getProperty("proovy.run.coordinator.enabled", Boolean.class))
                            .isTrue();
                });
    }

    @Test
    @DisplayName("production 환경에서 Naver 설정이 모두 채워지면 NaverOAuthClient가 활성화된다")
    void enablesNaverWhenConfiguredInProduction() {
        context.withPropertyValues(
                        "spring.profiles.active=prod",
                        "KAKAO_CLIENT_ID=prod-kakao-id",
                        "KAKAO_CLIENT_SECRET=prod-kakao-secret",
                        "OAUTH_NAVER_ENABLED=true",
                        "NAVER_CLIENT_ID=prod-naver-id",
                        "NAVER_CLIENT_SECRET=prod-naver-secret",
                        "NAVER_REDIRECT_URI=https://proovy.ai.kr/oauth/naver/callback",
                        "BRAIN_BASE_URL=https://proovy-brain-api-000000000002.asia-northeast3.run.app",
                        "BRAIN_ID_TOKEN_AUDIENCE=https://proovy-brain-api-000000000002.asia-northeast3.run.app",
                        "GCS_PROJECT_ID=proovy-prod-example")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    NaverOAuthClient naverClient = ctx.getBean(NaverOAuthClient.class);
                    assertThat(naverClient.isEnabled()).isTrue();
                    assertThat(naverClient.generateAuthUrl("test-state"))
                            .contains("client_id=prod-naver-id")
                            .contains("state=test-state");
                });
    }
}
