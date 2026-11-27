package com.proovy.domain.run.dispatch;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * {@code /internal/v1/worker/**} 전용 fail-closed 인증 필터.
 * 사용자 JWT나 무토큰·위조 OIDC 토큰은 즉시 401/403으로 거부하며 절대 다음 필터나 컨트롤러로 통과시키지 않는다.
 */
@Slf4j
public class InternalOidcAuthFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final SimpleGrantedAuthority WORKER_ROLE = new SimpleGrantedAuthority("ROLE_INTERNAL_WORKER");

    private final InternalOidcTokenVerifier verifier;

    public InternalOidcAuthFilter(InternalOidcTokenVerifier verifier) {
        this.verifier = verifier;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (verifier == null) {
            reject(response, HttpServletResponse.SC_FORBIDDEN, "internal worker endpoint disabled");
            return;
        }
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            reject(response, HttpServletResponse.SC_UNAUTHORIZED, "missing bearer token");
            return;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        try {
            InternalOidcTokenVerifier.VerifiedWorker worker = verifier.verify(token);
            UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                    worker.email(), null, List.of(WORKER_ROLE));
            SecurityContextHolder.getContext().setAuthentication(auth);
        } catch (InternalOidcTokenVerifier.VerificationException e) {
            log.warn("internal worker auth rejected: path={}, reason={}", request.getRequestURI(), e.getMessage());
            reject(response, e.isForbidden() ? HttpServletResponse.SC_FORBIDDEN : HttpServletResponse.SC_UNAUTHORIZED,
                    e.getMessage());
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static void reject(HttpServletResponse response, int status, String message) throws IOException {
        SecurityContextHolder.clearContext();
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"error\":\"unauthorized_worker\",\"message\":\""
                + message.replace("\"", "") + "\"}");
    }
}
