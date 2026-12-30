package com.ledgerflow.security;

import com.ledgerflow.domain.UserSession;
import com.ledgerflow.exception.PoolExhaustionDetector;
import com.ledgerflow.repository.UserSessionRepository;
import com.ledgerflow.service.IdempotencyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * CSRF protection for cookie-session requests (SAAS §8.1). State-changing
 * requests authenticated via the session cookie must carry the
 * {@code X-CSRF-Token} issued at login; the token is compared (hashed)
 * against the session row. Requests authenticated with HTTP Basic or an
 * API credential carry no cookie and are exempt (they are not ambient
 * browser credentials). Safe methods and the pre-auth endpoints
 * (login/forgot/reset/demo-sandbox) are exempt.
 *
 * <p>when the database connection pool is exhausted
 * mid-filter (session reload for the token comparison), the filter
 * writes 503 {@code POOL_EXHAUSTED} in the standard error shape, the
 * same code and message as the handler path — the exception does not
 * escape as a 500. A missing or invalid token is still a 403.
 */
@Component
public class CsrfCheckFilter extends OncePerRequestFilter {

    private static final Set<String> STATE_CHANGING = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> EXEMPT_PATHS = Set.of(
        "/api/v1/auth/login", "/api/v1/auth/forgot-password", "/api/v1/auth/reset-password",
        // Demo sandbox creation (V10) is pre-auth like login: no
        // session exists yet to bind a CSRF token to. It only ever
        // creates a fresh sandbox for the caller; it cannot act on
        // an existing session's data.
        "/api/v1/demo/sandbox");

    private final UserSessionRepository sessionRepository;

    public CsrfCheckFilter(UserSessionRepository sessionRepository) {
        this.sessionRepository = sessionRepository;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        boolean sessionAuth = Boolean.TRUE.equals(
            request.getAttribute(SessionAuthenticationFilter.ATTR_SESSION_AUTH));
        String path = request.getRequestURI();
        if (sessionAuth && STATE_CHANGING.contains(request.getMethod())
                && !EXEMPT_PATHS.contains(path)
                && !path.startsWith("/api/v1/invitations/")) {
            Object sessionId = request.getAttribute(SessionAuthenticationFilter.ATTR_SESSION_ID);
            String token = request.getHeader("X-CSRF-Token");
            boolean ok = false;
            if (sessionId instanceof java.util.UUID id && token != null && !token.isBlank()) {
                UserSession session;
                try {
                    session = sessionRepository.findById(id).orElse(null);
                } catch (RuntimeException ex) {
                    if (PoolExhaustionDetector.isPoolExhaustion(ex)) {
                        // same 503 as the session
                        // filter and the handler path.
                        PoolExhaustionDetector.writeServiceUnavailable(response, path, ex);
                        return;
                    }
                    throw ex;
                }
                ok = session != null && session.getCsrfTokenHash() != null
                    && session.getCsrfTokenHash().equals(IdempotencyService.sha256Hex(token));
            }
            if (!ok) {
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                response.setContentType("application/json");
                response.getWriter().write(
                    "{\"status\":403,\"error\":\"Forbidden\",\"message\":\"Forbidden: missing or invalid CSRF token\"}");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
