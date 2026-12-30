package com.ledgerflow.security;

import com.ledgerflow.domain.UserSession;
import com.ledgerflow.repository.UserSessionRepository;
import com.ledgerflow.service.IdempotencyService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.CannotCreateTransactionException;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * the CSRF filter does DB work on the request path
 * too ({@code findById} for session-authenticated mutations), so pool
 * exhaustion there gets the same 503 {@code POOL_EXHAUSTED}
 * treatment as the session filter and the handler path — not a 500
 * from the container. Red-green: on the old code the 503 test fails
 * (the exception propagates out of the filter).
 */
class CsrfCheckFilterTest {

    private final UserSessionRepository sessionRepository = mock(UserSessionRepository.class);
    private final CsrfCheckFilter filter = new CsrfCheckFilter(sessionRepository);

    private static CannotCreateTransactionException poolExhaustion() {
        var cause = new java.sql.SQLTransientConnectionException(
            "HikariPool - Connection is not available, request timed out after 5000ms");
        return new CannotCreateTransactionException(
            "Could not open JDBC Connection for transaction", cause);
    }

    private MockHttpServletRequest sessionPost(UUID sessionId, String csrfToken) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/merchants");
        req.setAttribute(SessionAuthenticationFilter.ATTR_SESSION_AUTH, Boolean.TRUE);
        req.setAttribute(SessionAuthenticationFilter.ATTR_SESSION_ID, sessionId);
        if (csrfToken != null) {
            req.addHeader("X-CSRF-Token", csrfToken);
        }
        return req;
    }

    private UserSession sessionWithCsrf(UUID id) {
        UserSession session = new UserSession();
        session.setId(id);
        session.setCsrfTokenHash(IdempotencyService.sha256Hex("csrf-tok"));
        return session;
    }

    @Test
    void poolExhaustionOnSessionReloadIs503Not500() throws Exception {
        UUID sessionId = UUID.randomUUID();
        when(sessionRepository.findById(sessionId)).thenThrow(poolExhaustion());
        MockHttpServletRequest req = sessionPost(sessionId, "csrf-tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(503, res.getStatus());
        String body = res.getContentAsString();
        assertTrue(body.contains("\"code\":\"POOL_EXHAUSTED\""), body);
        assertTrue(body.contains("\"status\":503"), body);
        String header = res.getHeader("X-Correlation-Id");
        assertNotNull(header, "X-Correlation-Id header must be present");
        assertTrue(body.contains("\"correlationId\":\"" + header + "\""),
            "body and header correlation ids must match, got: " + body);
        assertNull(chain.getRequest(), "pool-exhausted request must not reach the chain");
    }

    @Test
    void nonPoolReloadFailureStillPropagates() {
        UUID sessionId = UUID.randomUUID();
        var ex = new CannotCreateTransactionException(
            "Could not open JDBC Connection for transaction",
            new RuntimeException("something else broke"));
        when(sessionRepository.findById(sessionId)).thenThrow(ex);
        MockHttpServletRequest req = sessionPost(sessionId, "csrf-tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        assertThrows(CannotCreateTransactionException.class,
            () -> filter.doFilter(req, res, chain));
        assertNull(chain.getRequest());
    }

    @Test
    void validCsrfTokenStillPasses() throws Exception {
        UUID sessionId = UUID.randomUUID();
        when(sessionRepository.findById(sessionId))
            .thenReturn(Optional.of(sessionWithCsrf(sessionId)));
        MockHttpServletRequest req = sessionPost(sessionId, "csrf-tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest(), "valid CSRF token must reach the chain");
    }

    @Test
    void missingCsrfTokenIsStill403Not503() throws Exception {
        UUID sessionId = UUID.randomUUID();
        when(sessionRepository.findById(sessionId))
            .thenReturn(Optional.of(sessionWithCsrf(sessionId)));
        MockHttpServletRequest req = sessionPost(sessionId, null);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(403, res.getStatus(), "missing CSRF token must stay a 403");
        assertTrue(res.getContentAsString().contains("missing or invalid CSRF token"));
        assertNull(chain.getRequest());
    }

    @Test
    void sessionDeletedBetweenFiltersIsStill403Not503() throws Exception {
        UUID sessionId = UUID.randomUUID();
        when(sessionRepository.findById(sessionId)).thenReturn(Optional.empty());
        MockHttpServletRequest req = sessionPost(sessionId, "csrf-tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(403, res.getStatus(), "session gone mid-request must stay a 403");
        assertNull(chain.getRequest());
    }

    @Test
    void safeMethodDoesNotTouchTheDatabase() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/merchants");
        req.setAttribute(SessionAuthenticationFilter.ATTR_SESSION_AUTH, Boolean.TRUE);
        req.setAttribute(SessionAuthenticationFilter.ATTR_SESSION_ID, UUID.randomUUID());
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest());
        verifyNoInteractions(sessionRepository);
    }

    @Test
    void demoSandboxCreationIsCsrfExemptLikeLogin() throws Exception {
        // Pre-auth endpoint (V10): even a request that already carries
        // a session (signed-in user clicking Try the demo) needs no
        // CSRF token, because it only creates a fresh sandbox.
        MockHttpServletRequest req = new MockHttpServletRequest(
            "POST", "/api/v1/demo/sandbox");
        req.setAttribute(SessionAuthenticationFilter.ATTR_SESSION_AUTH, Boolean.TRUE);
        req.setAttribute(SessionAuthenticationFilter.ATTR_SESSION_ID, UUID.randomUUID());
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest(), "demo sandbox creation must reach the chain");
        verifyNoInteractions(sessionRepository);
    }
}
