package com.proovy.domain.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.proovy.domain.auth.dto.request.KakaoLoginRequest;
import com.proovy.domain.auth.dto.request.NaverLoginRequest;
import com.proovy.domain.auth.dto.response.LoginResponse;
import com.proovy.domain.auth.dto.response.TokenDto;
import com.proovy.domain.auth.provider.KakaoOAuthClient;
import com.proovy.domain.auth.provider.NaverOAuthClient;
import com.proovy.domain.auth.repository.NaverStateRepository;
import com.proovy.domain.auth.repository.RefreshTokenRepository;
import com.proovy.domain.auth.service.AccessTokenBlacklistService;
import com.proovy.domain.auth.service.AuthService;
import com.proovy.domain.auth.service.JwtTokenProvider;
import com.proovy.domain.credit.service.CreditBalanceService;
import com.proovy.domain.user.entity.OAuthProvider;
import com.proovy.domain.user.entity.User;
import com.proovy.domain.user.repository.UserRepository;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.brain.BrainClientProperties;
import com.proovy.global.response.ErrorCode;
import com.proovy.global.security.CorsProperties;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * Task 2.31: staging 환경처럼 카카오만 설정되고 네이버 OAuth가 미설정/비활성화된 상태에서도
 * Server가 정상 기동·카카오 로그인을 처리하며, prod profile의 Brain id-token/CORS/Redis TLS/Postgres TLS 설정이
 * 올바르게 바인딩되는지 검증한다.
 */
class StagingKakaoOnlyStartupTest {

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties({CorsProperties.class, BrainClientProperties.class})
    static class StagingAuthTestConfig {
        @Bean
        WebClient webClient() {
            ExchangeFunction exchange = request -> {
                String url = request.url().toString();
                if (url.contains("kauth.kakao.com/oauth/token")) {
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                            .body("{\"token_type\":\"bearer\",\"access_token\":\"kakao-access-token\",\"expires_in\":3600}")
                            .build());
                }
                if (url.contains("kapi.kakao.com/v2/user/me")) {
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                            .body("{\"id\":123456789,\"kakao_account\":{\"email\":\"staging@example.com\"}}")
                            .build());
                }
                return Mono.error(new AssertionError("Unexpected outbound OAuth URL: " + url));
            };
            return WebClient.builder().exchangeFunction(exchange).build();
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
        UserRepository userRepository() {
            return mock(UserRepository.class);
        }

        @Bean
        JwtTokenProvider jwtTokenProvider() {
            return mock(JwtTokenProvider.class);
        }

        @Bean
        RefreshTokenRepository refreshTokenRepository() {
            return mock(RefreshTokenRepository.class);
        }

        @Bean
        AuthService authService(
                KakaoOAuthClient kakaoClient,
                NaverOAuthClient naverClient,
                NaverStateRepository naverStateRepository,
                UserRepository userRepository,
                JwtTokenProvider jwtTokenProvider,
                RefreshTokenRepository refreshTokenRepository) {
            return new AuthService(
                    kakaoClient,
                    naverClient,
                    naverStateRepository,
                    userRepository,
                    jwtTokenProvider,
                    refreshTokenRepository,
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
    @DisplayName("카카오만 설정된 staging 환경(prod profile, Naver 미설정)으로 정상 기동·카카오 로그인 성공 및 네이버 호출 차단")
    void startsWithKakaoOnlyAndDisablesNaverCleanly() {
        String stagingOrigin = "https://proovy-staging-example.web.app";
        String brainUrl = "https://proovy-brain-api-000000000001.asia-northeast3.run.app";

        context.withPropertyValues(
                        "spring.profiles.active=prod",
                        "KAKAO_CLIENT_ID=staging-kakao-id",
                        "KAKAO_CLIENT_SECRET=staging-kakao-secret",
                        "KAKAO_REDIRECT_URI=" + stagingOrigin + "/oauth/kakao/callback",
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

                    // Verify Kakao login + JWT issuance works with stubbed Kakao OAuth endpoints
                    User existingUser = User.builder()
                            .name("Staging User")
                            .nickname("staging")
                            .provider(OAuthProvider.KAKAO)
                            .providerUserId("123456789")
                            .email("staging@example.com")
                            .build();
                    ReflectionTestUtils.setField(existingUser, "id", 42L);
                    when(ctx.getBean(UserRepository.class)
                            .findByProviderAndProviderUserId(OAuthProvider.KAKAO, "123456789"))
                            .thenReturn(Optional.of(existingUser));
                    when(ctx.getBean(JwtTokenProvider.class).generateTokens(anyLong()))
                            .thenReturn(TokenDto.builder()
                                    .accessToken("jwt-access")
                                    .refreshToken("jwt-refresh")
                                    .accessTokenExpiresIn(3600L)
                                    .refreshTokenExpiresIn(604800L)
                                    .build());
                    when(ctx.getBean(RefreshTokenRepository.class).save(any())).thenAnswer(i -> i.getArgument(0));

                    LoginResponse loginResponse = authService.kakaoLogin(new KakaoLoginRequest("kakao-auth-code"));
                    assertThat(loginResponse.loginType()).isEqualTo("LOGIN");
                    assertThat(loginResponse.token().accessToken()).isEqualTo("jwt-access");

                    CorsProperties cors = ctx.getBean(CorsProperties.class);
                    assertThat(cors.allowedOriginPatterns()).containsExactly(stagingOrigin);

                    BrainClientProperties brain = ctx.getBean(BrainClientProperties.class);
                    assertThat(brain.baseUrl()).hasToString(brainUrl);
                    assertThat(brain.auth().mode()).isEqualTo(BrainClientProperties.AuthMode.ID_TOKEN);
                    assertThat(brain.auth().audience()).isEqualTo(brainUrl);

                    assertThat(ctx.getEnvironment().getProperty("spring.data.redis.ssl.enabled", Boolean.class))
                            .isTrue();
                    assertThat(ctx.getEnvironment().getProperty("spring.datasource.url"))
                            .contains("sslmode=require");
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
