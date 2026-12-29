package com.proovy.domain.run.dispatch;

/**
 * 내부 워커 엔드포인트({@code /internal/v1/worker/**}) 호출의 Bearer 토큰 검증 경계.
 * 운영은 Google OIDC ID token(서명·iss·exp·aud·email·email_verified)만 허용한다.
 */
public interface InternalOidcTokenVerifier {

    record VerifiedWorker(String email) {
    }

    class VerificationException extends RuntimeException {
        private final boolean forbidden;

        public VerificationException(String message, boolean forbidden) {
            super(message, null, false, false);
            this.forbidden = forbidden;
        }

        public boolean isForbidden() {
            return forbidden;
        }
    }

    VerifiedWorker verify(String bearerToken) throws VerificationException;
}
