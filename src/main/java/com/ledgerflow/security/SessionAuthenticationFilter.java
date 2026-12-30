package com.ledgerflow.security;

import com.ledgerflow.domain.UserSession;
import com.ledgerflow.exception.PoolExhaustionDetector;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.repository.UserSessionRepository;
import com.ledgerflow.service.IdempotencyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;

/**
 * Cookie-session authentication (SAAS §8.1): an HttpOnly SameSite cookie
 * carries a server-side session token. The raw token is never stored;
 * only its SHA-256 hash lives in user_sessions. A revoked or expired
 * session authenticates nothing and falls through to HTTP Basic.
 * Sets request attributes lf.sessionAuth / lf.sessionId / lf.sessionTenant
 * for the CSRF and tenant-context filters downstream.
 *
 * <p>Demo sandbox sessions (V10): a session whose selected tenant is
 * an expired sandbox authenticates nothing, even before the hourly
 * purge deletes the tenant — expiry is enforced lazily here, at the
 * first request after the TTL, not only by the cleanup worker.
 *
 * <p>When the database connection pool is exhausted
 * mid-filter (session lookup or user load), the filter writes 503
 * {@code POOL_EXHAUSTED} in the standard error shape, the same code
 * and message as the handler path — it does not fall through to a
 * 401, and the exception does not escape as a 500. A genuinely
 * missing, expired, revoked or invalid session still falls through
 * to HTTP Basic / 401, exactly as before.
 */
@Component
public class SessionAuthenticationFilter extends OncePerRequestFilter {

    public static final String COOKIE_NAME = "LF_SESSION";
    public static final String ATTR_SESSION_AUTH = "lf.sessionAuth";
    public static final String ATTR_SESSION_ID = "lf.sessionId";
    public static final String ATTR_SESSION_TENANT = "lf.sessionTenant";

    private final UserSessionRepository sessionRepository;
    private final AppUserDetailsService userDetailsService;
    private final TenantRepository tenantRepository;

    public SessionAuthenticationFilter(UserSessionRepository sessionRepository,
                                       AppUserDetailsService userDetailsService,
                                       TenantRepository tenantRepository) {
        this.sessionRepository = sessionRepository;
        this.userDetailsService = userDetailsService;
        this.tenantRepository = tenantRepository;
    }

    /** True when the session's tenant is a demo sandbox past its TTL. */
    private boolean isExpiredSandboxSession(UserSession session) {
        if (session.getCurrentTenantId() == null) return false;
        return tenantRepository.findById(session.getCurrentTenantId())
            .map(t -> t.isExpiredSandbox(Instant.now()))
            .orElse(false);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String rawToken = cookieValue(request, COOKIE_NAME);
        if (rawToken != null && SecurityContextHolder.getContext().getAuthentication() == null) {
            String hash = IdempotencyService.sha256Hex(rawToken);
            UserSession session;
            boolean expiredSandbox;
            try {
                session = sessionRepository.findByTokenHash(hash).orElse(null);
                expiredSandbox = session != null && isExpiredSandboxSession(session);
            } catch (RuntimeException ex) {
                if (PoolExhaustionDetector.isPoolExhaustion(ex)) {
                    // the pool died mid-filter, before
                    // the DispatcherServlet, so the handler's 503 cannot
                    // catch this — write it here, in the same shape.
                    PoolExhaustionDetector.writeServiceUnavailable(
                        response, request.getRequestURI(), ex);
                    return;
                }
                throw ex;
            }
            if (session != null && session.isUsable() && !expiredSandbox) {
                try {
                    UserDetails principal = userDetailsService.loadUserById(session.getUserId());
                    if (principal.isEnabled()) {
                        UsernamePasswordAuthenticationToken auth =
                            new UsernamePasswordAuthenticationToken(
                                principal, null, principal.getAuthorities());
                        SecurityContextHolder.getContext().setAuthentication(auth);
                        request.setAttribute(ATTR_SESSION_AUTH, Boolean.TRUE);
                        request.setAttribute(ATTR_SESSION_ID, session.getId());
                        request.setAttribute(ATTR_SESSION_TENANT, session.getCurrentTenantId());
                        try {
                            session.setLastSeenAt(Instant.now());
                            sessionRepository.save(session);
                        } catch (RuntimeException ignored) {
                            // Best-effort lastSeenAt write: a failure
                            // here (including pool exhaustion) must not
                            // fail an already-authenticated request.
                        }
                    }
                } catch (Exception ex) {
                    if (PoolExhaustionDetector.isPoolExhaustion(ex)) {
                        // the Phase 3 live case. The
                        // old code swallowed every failure here, so a
                        // pool-exhausted user-load fell through to
                        // Basic auth and came back 401 (16×401 in the
                        // Phase 3 burst, all sharing one session
                        // cookie). A pool failure is degradation, not
                        // a bad session, so it is a 503; anything else
                        // still falls through to Basic / 401 below.
                        PoolExhaustionDetector.writeServiceUnavailable(
                            response, request.getRequestURI(), ex);
                        return;
                    }
                    // Unknown / disabled user: fall through to Basic / 401.
                }
            }
        }
        chain.doFilter(request, response);
    }

    private String cookieValue(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) return c.getValue();
        }
        return null;
    }
}
