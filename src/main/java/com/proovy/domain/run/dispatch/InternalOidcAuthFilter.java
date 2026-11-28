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
 * 일반 Cloud Tasks 워커 경로({@code ROLE_INTERNAL_WORKER})와 운영자 복구 경로({@code /runs/repair},
 * {@code ROLE_INTERNAL_REPAIR})를 별도 검증기·별도 권한으로 격리한다.
 */
@Slf4j
public class InternalOidcAuthFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final String REPAIR_PATH = "/internal/v1/worker/runs/repair";
    private static final SimpleGrantedAuthority WORKER_ROLE = new SimpleGrantedAuthority("ROLE_INTERNAL_WORKER");
    private static final SimpleGrantedAuthority REPAIR_ROLE = new SimpleGrantedAuthority("ROLE_INTERNAL_REPAIR");

    private final InternalOidcTokenVerifier workerVerifier;
    private final InternalOidcTokenVerifier repairVerifier;

    public InternalOidcAuthFilter(InternalOidcTokenVerifier workerVerifier) {
        this(workerVerifier, null);
    }

    public InternalOidcAuthFilter(
            InternalOidcTokenVerifier workerVerifier,
            InternalOidcTokenVerifier repairVerifier) {
        this.workerVerifier = workerVerifier;
        this.repairVerifier = repairVerifier;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        boolean isRepair = REPAIR_PATH.equals(request.getRequestURI());
        InternalOidcTokenVerifier activeVerifier = isRepair ? repairVerifier : workerVerifier;
        SimpleGrantedAuthority grantedRole = isRepair ? REPAIR_ROLE : WORKER_ROLE;

        if (activeVerifier == null) {
            reject(response, HttpServletResponse.SC_FORBIDDEN,
                    isRepair ? "internal repair endpoint disabled" : "internal worker endpoint disabled");
            return;
        }
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            reject(response, HttpServletResponse.SC_UNAUTHORIZED, "missing bearer token");
            return;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        try {
            InternalOidcTokenVerifier.VerifiedWorker worker = activeVerifier.verify(token);
            UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                    worker.email(), null, List.of(grantedRole));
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
