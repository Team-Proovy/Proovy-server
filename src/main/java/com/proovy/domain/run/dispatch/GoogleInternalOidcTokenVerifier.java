package com.proovy.domain.run.dispatch;

import com.google.api.client.json.webtoken.JsonWebSignature;
import com.google.api.client.util.Clock;
import com.google.auth.oauth2.TokenVerifier;
import java.security.PublicKey;
import java.util.Set;

/**
 * Google OIDC ID token 검증기({@code com.google.auth.oauth2.TokenVerifier} 기반).
 * RS256 서명·만료({@code exp})·발급자({@code iss})·고정 대상({@code aud})·허용 서비스 계정({@code email})·
 * {@code email_verified == true}를 fail-closed로 모두 검증한다.
 */
public class GoogleInternalOidcTokenVerifier implements InternalOidcTokenVerifier {

    private static final Set<String> ALLOWED_ISSUERS = Set.of(
            "https://accounts.google.com",
            "accounts.google.com");

    private final TokenVerifier verifier;
    private final String expectedAudience;
    private final String allowedEmail;

    public GoogleInternalOidcTokenVerifier(String expectedAudience, String allowedEmail) {
        this(TokenVerifier.newBuilder().setAudience(expectedAudience).build(), expectedAudience, allowedEmail);
    }

    /** 오프라인 테스트용: 고정 RSA 공개키·시계로 실제 RS256 서명·만료·클레임을 검증한다. */
    public GoogleInternalOidcTokenVerifier(
            String expectedAudience, String allowedEmail, PublicKey publicKey, Clock clock) {
        this(TokenVerifier.newBuilder()
                .setAudience(expectedAudience)
                .setPublicKey(publicKey)
                .setClock(clock)
                .build(), expectedAudience, allowedEmail);
    }

    private GoogleInternalOidcTokenVerifier(TokenVerifier verifier, String expectedAudience, String allowedEmail) {
        if (expectedAudience == null || expectedAudience.isBlank()) {
            throw new IllegalArgumentException("workerAudience must not be blank");
        }
        if (allowedEmail == null || allowedEmail.isBlank()) {
            throw new IllegalArgumentException("allowedServiceAccountEmail must not be blank");
        }
        this.verifier = verifier;
        this.expectedAudience = expectedAudience;
        this.allowedEmail = allowedEmail;
    }

    @Override
    public VerifiedWorker verify(String bearerToken) throws VerificationException {
        if (bearerToken == null || bearerToken.isBlank()) {
            throw new VerificationException("missing worker token", false);
        }
        JsonWebSignature jws;
        try {
            jws = verifier.verify(bearerToken);
        } catch (TokenVerifier.VerificationException | RuntimeException e) {
            throw new VerificationException("invalid OIDC token", false);
        }
        var payload = jws.getPayload();
        if (payload.getExpirationTimeSeconds() == null) {
            throw new VerificationException("OIDC token missing expiration", false);
        }
        String issuer = payload.getIssuer();
        if (issuer == null || !ALLOWED_ISSUERS.contains(issuer)) {
            throw new VerificationException("untrusted OIDC issuer", true);
        }
        Object aud = payload.getAudience();
        if (!expectedAudience.equals(aud)) {
            throw new VerificationException("OIDC audience mismatch", true);
        }
        Object emailObj = payload.get("email");
        Object verifiedObj = payload.get("email_verified");
        boolean emailVerified = Boolean.TRUE.equals(verifiedObj)
                || "true".equalsIgnoreCase(String.valueOf(verifiedObj));
        if (!(emailObj instanceof String email) || !emailVerified || !allowedEmail.equalsIgnoreCase(email)) {
            throw new VerificationException("unauthorized worker service account", true);
        }
        return new VerifiedWorker(email);
    }
}
