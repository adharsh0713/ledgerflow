package com.ledgerflow.security;

import com.ledgerflow.domain.Tenant;
import com.ledgerflow.domain.UserSession;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.repository.UserSessionRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * pool exhaustion inside the session filter must be
 * a 503 {@code POOL_EXHAUSTED}, like the handler path — not a 401
 * fall-through and not a 500. Red-green: on the old code the two
 * 503 tests fail — the lookup failure propagates (500) and the
 * user-load failure is swallowed, so the request falls through to
 * Basic auth and comes back 401 (the 16×401 measured live in Phase 3,
 * all sharing one session cookie).
 */
class SessionAuthenticationFilterTest {

    private final UserSessionRepository sessionRepository = mock(UserSessionRepository.class);
    private final AppUserDetailsService userDetailsService = mock(AppUserDetailsService.class);
    private final TenantRepository tenantRepository = mock(TenantRepository.class);
    private final SessionAuthenticationFilter filter =
        new SessionAuthenticationFilter(sessionRepository, userDetailsService, tenantRepository);

    @BeforeEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void clearSecurityContextAgain() {
        SecurityContextHolder.clearContext();
    }

    private static CannotCreateTransactionException poolExhaustion() {
        var cause = new java.sql.SQLTransientConnectionException(
            "HikariPool - Connection is not available, request timed out after 5000ms");
        return new CannotCreateTransactionException(
            "Could not open JDBC Connection for transaction", cause);
    }

    private MockHttpServletRequest sessionRequest() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/merchants");
        req.setCookies(new Cookie(SessionAuthenticationFilter.COOKIE_NAME, "tok-123"));
        return req;
    }

    private UserSession usableSession() {
        UserSession session = new UserSession();
        session.setId(UUID.randomUUID());
        session.setUserId(UUID.randomUUID());
        session.setExpiresAt(Instant.now().plusSeconds(3600));
        session.setRevoked(false);
        return session;
    }

    private UserDetails enabledUser() {
        UserDetails user = mock(UserDetails.class);
        when(user.isEnabled()).thenReturn(true);
        when(user.getAuthorities()).thenReturn(List.of());
        return user;
    }

    @Test
    void poolExhaustionOnSessionLookupIs503Not500() throws Exception {
        when(sessionRepository.findByTokenHash(anyString())).thenThrow(poolExhaustion());
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(503, res.getStatus());
        String body = res.getContentAsString();
        assertTrue(body.contains("\"code\":\"POOL_EXHAUSTED\""), body);
        assertTrue(body.contains("\"status\":503"), body);
        assertTrue(body.contains("database connection pool is exhausted"), body);
        assertCorrelationId(res, body);
        assertNull(chain.getRequest(), "pool-exhausted request must not reach the chain");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void poolExhaustionOnUserLoadIs503Not401() throws Exception {
        // The Phase 3 live case: the lookup succeeded, then the
        // user-load hit the exhausted pool and the old code swallowed
        // it, so the request fell through to Basic auth → 401.
        UserSession session = usableSession();
        when(sessionRepository.findByTokenHash(anyString()))
            .thenReturn(Optional.of(session));
        when(userDetailsService.loadUserById(any())).thenThrow(poolExhaustion());
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(503, res.getStatus());
        assertTrue(res.getContentAsString().contains("\"code\":\"POOL_EXHAUSTED\""));
        assertCorrelationId(res, res.getContentAsString());
        assertNull(chain.getRequest(), "pool-exhausted request must not reach the chain");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void nonPoolLookupFailureStillPropagates() {
        var ex = new CannotCreateTransactionException(
            "Could not open JDBC Connection for transaction",
            new RuntimeException("something else broke"));
        when(sessionRepository.findByTokenHash(anyString())).thenThrow(ex);
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        assertThrows(CannotCreateTransactionException.class,
            () -> filter.doFilter(req, res, chain));
        assertNull(chain.getRequest());
    }

    @Test
    void expiredSessionStillFallsThroughTo401Path() throws Exception {
        UserSession session = usableSession();
        session.setExpiresAt(Instant.now().minusSeconds(60));
        when(sessionRepository.findByTokenHash(anyString()))
            .thenReturn(Optional.of(session));
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(), "expired session must not be a 503");
        assertNotNull(chain.getRequest(), "expired session must fall through to Basic / 401");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void unknownTokenStillFallsThroughTo401Path() throws Exception {
        when(sessionRepository.findByTokenHash(anyString())).thenReturn(Optional.empty());
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(), "unknown token must not be a 503");
        assertNotNull(chain.getRequest(), "unknown token must fall through to Basic / 401");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void unknownUserStillFallsThroughTo401Path() throws Exception {
        UserSession session = usableSession();
        when(sessionRepository.findByTokenHash(anyString()))
            .thenReturn(Optional.of(session));
        when(userDetailsService.loadUserById(any()))
            .thenThrow(new UsernameNotFoundException("User not found"));
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(), "unknown user must not be a 503");
        assertNotNull(chain.getRequest(), "unknown user must fall through to Basic / 401");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void disabledUserStillFallsThroughTo401Path() throws Exception {
        UserSession session = usableSession();
        when(sessionRepository.findByTokenHash(anyString()))
            .thenReturn(Optional.of(session));
        UserDetails user = mock(UserDetails.class);
        when(user.isEnabled()).thenReturn(false);
        when(userDetailsService.loadUserById(any())).thenReturn(user);
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(), "disabled user must not be a 503");
        assertNotNull(chain.getRequest(), "disabled user must fall through to Basic / 401");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void validSessionStillAuthenticates() throws Exception {
        UserSession session = usableSession();
        when(sessionRepository.findByTokenHash(anyString()))
            .thenReturn(Optional.of(session));
        UserDetails user = enabledUser();
        when(userDetailsService.loadUserById(any())).thenReturn(user);
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest(), "valid session must reach the chain");
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals(Boolean.TRUE, req.getAttribute(SessionAuthenticationFilter.ATTR_SESSION_AUTH));
        assertEquals(session.getId(), req.getAttribute(SessionAuthenticationFilter.ATTR_SESSION_ID));
    }

    @Test
    void lastSeenSaveFailureDoesNotFailAuthenticatedRequest() throws Exception {
        // The lastSeenAt write is best-effort: even a pool-exhaustion
        // failure on the write must not fail an already-authenticated
        // request (the old code already swallowed it; pin the rule).
        UserSession session = usableSession();
        when(sessionRepository.findByTokenHash(anyString()))
            .thenReturn(Optional.of(session));
        UserDetails user = enabledUser();
        when(userDetailsService.loadUserById(any())).thenReturn(user);
        when(sessionRepository.save(any())).thenThrow(poolExhaustion());
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest(), "save failure must not fail the request");
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
    }

    private void assertCorrelationId(MockHttpServletResponse res, String body) {
        String header = res.getHeader("X-Correlation-Id");
        assertNotNull(header, "X-Correlation-Id header must be present");
        assertTrue(!header.isBlank());
        assertTrue(body.contains("\"correlationId\":\"" + header + "\""),
            "body and header correlation ids must match, got: " + body);
    }

    @Test
    void expiredSandboxSessionDoesNotAuthenticate() throws Exception {
        UserSession session = usableSession();
        UUID tenantId = UUID.randomUUID();
        session.setCurrentTenantId(tenantId);
        Tenant sandbox = new Tenant();
        sandbox.setSandbox(true);
        sandbox.setExpiresAt(Instant.now().minusSeconds(60));
        when(sessionRepository.findByTokenHash(anyString()))
            .thenReturn(Optional.of(session));
        when(tenantRepository.findById(tenantId)).thenReturn(Optional.of(sandbox));
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(), "expired sandbox must not be a 503");
        assertNotNull(chain.getRequest(), "expired sandbox session falls through to 401");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void liveSandboxSessionStillAuthenticates() throws Exception {
        UserSession session = usableSession();
        UUID tenantId = UUID.randomUUID();
        session.setCurrentTenantId(tenantId);
        Tenant sandbox = new Tenant();
        sandbox.setSandbox(true);
        sandbox.setExpiresAt(Instant.now().plusSeconds(3600));
        when(sessionRepository.findByTokenHash(anyString()))
            .thenReturn(Optional.of(session));
        when(tenantRepository.findById(tenantId)).thenReturn(Optional.of(sandbox));
        UserDetails user = enabledUser();
        when(userDetailsService.loadUserById(any())).thenReturn(user);
        MockHttpServletRequest req = sessionRequest();
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals(Boolean.TRUE, req.getAttribute(SessionAuthenticationFilter.ATTR_SESSION_AUTH));
    }
}
