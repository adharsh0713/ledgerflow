package com.ledgerflow.security;

import com.ledgerflow.domain.UserSession;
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
 */
@Component
public class SessionAuthenticationFilter extends OncePerRequestFilter {

    public static final String COOKIE_NAME = "LF_SESSION";
    public static final String ATTR_SESSION_AUTH = "lf.sessionAuth";
    public static final String ATTR_SESSION_ID = "lf.sessionId";
    public static final String ATTR_SESSION_TENANT = "lf.sessionTenant";

    private final UserSessionRepository sessionRepository;
    private final AppUserDetailsService userDetailsService;

    public SessionAuthenticationFilter(UserSessionRepository sessionRepository,
                                       AppUserDetailsService userDetailsService) {
        this.sessionRepository = sessionRepository;
        this.userDetailsService = userDetailsService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String rawToken = cookieValue(request, COOKIE_NAME);
        if (rawToken != null && SecurityContextHolder.getContext().getAuthentication() == null) {
            String hash = IdempotencyService.sha256Hex(rawToken);
            UserSession session = sessionRepository.findByTokenHash(hash).orElse(null);
            if (session != null && session.isUsable()) {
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
                        session.setLastSeenAt(Instant.now());
                        sessionRepository.save(session);
                    }
                } catch (Exception ignored) {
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
