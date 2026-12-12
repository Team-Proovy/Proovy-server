package com.proovy.domain.run.dispatch;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 로컬/테스트 프로파일 전용 내부 워커 shared-token 검증기(prod 프로파일에서는 기동 시 차단된다).
 */
public class SharedTokenInternalVerifier implements InternalOidcTokenVerifier {

    private final byte[] expected;
    private final String identity;

    public SharedTokenInternalVerifier(String sharedToken, String identity) {
        if (sharedToken == null || sharedToken.isBlank()) {
            throw new IllegalArgumentException("proovy.run.dispatch.shared-token is required for shared-token auth");
        }
        this.expected = sharedToken.getBytes(StandardCharsets.UTF_8);
        this.identity = identity == null || identity.isBlank() ? "local-worker@proovy.local" : identity;
    }

    @Override
    public VerifiedWorker verify(String bearerToken) throws VerificationException {
        if (bearerToken == null || bearerToken.isBlank()) {
            throw new VerificationException("missing worker token", false);
        }
        byte[] actual = bearerToken.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new VerificationException("invalid worker token", true);
        }
        return new VerifiedWorker(identity);
    }
}
