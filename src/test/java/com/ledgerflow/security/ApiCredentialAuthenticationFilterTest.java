package com.ledgerflow.security;

import com.ledgerflow.domain.ApiCredential;
import com.ledgerflow.repository.ApiCredentialRepository;
import com.ledgerflow.service.IdempotencyService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.CannotCreateTransactionException;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * the API-credential filter does DB work on the
 * request path too ({@code findByPublicId}), so pool exhaustion
 * there gets the same 503 {@code POOL_EXHAUSTED} treatment as the
 * session filter and the handler path — not a 500 from the container.
 * Red-green: on the old code the 503 test fails (the exception
 * propagates out of the filter).
 */
class ApiCredentialAuthenticationFilterTest {

    private final ApiCredentialRepository credentialRepository = mock(ApiCredentialRepository.class);
    private final ApiCredentialAuthenticationFilter filter =
        new ApiCredentialAuthenticationFilter(credentialRepository);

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

    private MockHttpServletRequest credentialRequest(String username, String secret) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/merchants");
        String decoded = username + ":" + secret;
        String header = "Basic " + Base64.getEncoder()
            .encodeToString(decoded.getBytes(StandardCharsets.UTF_8));
        req.addHeader("Authorization", header);
        return req;
    }

    private ApiCredential activeCredential() {
        ApiCredential cred = new ApiCredential();
        cred.setId(UUID.randomUUID());
        cred.setTenantId(UUID.randomUUID());
        cred.setMerchantId(UUID.randomUUID());
        cred.setPublicId("ak_test123");
        cred.setSecretHash(IdempotencyService.sha256Hex("secret"));
        cred.setScopes("payments.read");
        cred.setStatus("ACTIVE");
        return cred;
    }

    @Test
    void poolExhaustionOnCredentialLookupIs503Not500() throws Exception {
        when(credentialRepository.findByPublicId("ak_test123")).thenThrow(poolExhaustion());
        MockHttpServletRequest req = credentialRequest("ak_test123", "secret");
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
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void nonPoolLookupFailureStillPropagates() {
        var ex = new CannotCreateTransactionException(
            "Could not open JDBC Connection for transaction",
            new RuntimeException("something else broke"));
        when(credentialRepository.findByPublicId("ak_test123")).thenThrow(ex);
        MockHttpServletRequest req = credentialRequest("ak_test123", "secret");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        assertThrows(CannotCreateTransactionException.class,
            () -> filter.doFilter(req, res, chain));
        assertNull(chain.getRequest());
    }

    @Test
    void validCredentialStillAuthenticates() throws Exception {
        when(credentialRepository.findByPublicId("ak_test123"))
            .thenReturn(Optional.of(activeCredential()));
        MockHttpServletRequest req = credentialRequest("ak_test123", "secret");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest(), "valid credential must reach the chain");
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void revokedCredentialStillFallsThrough() throws Exception {
        ApiCredential cred = activeCredential();
        cred.setStatus("REVOKED");
        when(credentialRepository.findByPublicId("ak_test123"))
            .thenReturn(Optional.of(cred));
        MockHttpServletRequest req = credentialRequest("ak_test123", "secret");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(), "revoked credential must not be a 503");
        assertNotNull(chain.getRequest(), "revoked credential must fall through");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void wrongSecretStillFallsThrough() throws Exception {
        when(credentialRepository.findByPublicId("ak_test123"))
            .thenReturn(Optional.of(activeCredential()));
        MockHttpServletRequest req = credentialRequest("ak_test123", "wrong-secret");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(), "wrong secret must not be a 503");
        assertNotNull(chain.getRequest(), "wrong secret must fall through");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void malformedBasicHeaderStillFallsThrough() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/merchants");
        req.addHeader("Authorization", "Basic !!!not-base64!!!");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest(), "malformed header must fall through to Basic auth");
    }

    @Test
    void lastUsedSaveFailureDoesNotFailAuthenticatedRequest() throws Exception {
        // The lastUsedAt write is best-effort, like the session
        // filter's lastSeenAt write: a failure on it must not fail
        // an already-authenticated request.
        when(credentialRepository.findByPublicId("ak_test123"))
            .thenReturn(Optional.of(activeCredential()));
        when(credentialRepository.save(any())).thenThrow(poolExhaustion());
        MockHttpServletRequest req = credentialRequest("ak_test123", "secret");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest(), "save failure must not fail the request");
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
    }
}
