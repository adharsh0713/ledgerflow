package com.ledgerflow.security;

import com.ledgerflow.service.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Failed HTTP Basic logins are audit events (Phase 5). The entry point
 * still returns a plain 401; the audit row carries the attempted
 * username and the client IP, never the password, and a null entity id
 * so the row cannot leak whether the account exists.
 */
class BasicAuthFailureAuditEntryPointTest {

    private BasicAuthFailureAuditEntryPoint entryPoint(AuditService audit) {
        return new BasicAuthFailureAuditEntryPoint(audit, new LoginRateLimiter());
    }

    private MockHttpServletRequest basicRequest(String username, String password) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        String creds = Base64.getEncoder().encodeToString(
            (username + ":" + password).getBytes(StandardCharsets.UTF_8));
        req.addHeader("Authorization", "Basic " + creds);
        req.setRemoteAddr("10.0.0.9");
        return req;
    }

    @Test
    void failedBasicLoginIsAuditedAndStillReturns401() throws Exception {
        AuditService audit = mock(AuditService.class);
        MockHttpServletResponse res = new MockHttpServletResponse();
        entryPoint(audit).commence(basicRequest("operator", "wrong-password"),
            res, new BadCredentialsException("Bad credentials"));
        assertEquals(401, res.getStatus());
        assertTrue(res.getHeader("WWW-Authenticate").contains("LedgerFlow"));
        verify(audit).logRich(eq("LOGIN_FAILED"), eq("AppUser"), isNull(),
            eq("Failed Basic login for operator"), any(), eq("DENIED"),
            eq("INVALID_CREDENTIALS"), any());
    }

    @Test
    void auditRowNeverContainsTheAttemptedPassword() throws Exception {
        AuditService audit = mock(AuditService.class);
        org.mockito.ArgumentCaptor<String> details = org.mockito.ArgumentCaptor.forClass(String.class);
        entryPoint(audit).commence(basicRequest("operator", "hunter2-secret"),
            new MockHttpServletResponse(), new BadCredentialsException("Bad credentials"));
        verify(audit).logRich(eq("LOGIN_FAILED"), eq("AppUser"), isNull(),
            details.capture(), any(), eq("DENIED"), eq("INVALID_CREDENTIALS"), any());
        assertTrue(!details.getValue().contains("hunter2-secret"));
        org.mockito.ArgumentCaptor<String> metadata = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(audit).logRich(eq("LOGIN_FAILED"), eq("AppUser"), isNull(), any(), any(),
            eq("DENIED"), eq("INVALID_CREDENTIALS"), metadata.capture());
        assertTrue(metadata.getValue().contains("10.0.0.9"));
    }

    @Test
    void requestWithoutCredentialsIsNotAudited() throws Exception {
        AuditService audit = mock(AuditService.class);
        MockHttpServletRequest req = new MockHttpServletRequest();
        entryPoint(audit).commence(req, new MockHttpServletResponse(),
            new BadCredentialsException("Bad credentials"));
        verify(audit, never()).logRich(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void failureCountsTowardsTheLoginRateLimiter() throws Exception {
        LoginRateLimiter limiter = new LoginRateLimiter();
        BasicAuthFailureAuditEntryPoint ep =
            new BasicAuthFailureAuditEntryPoint(mock(AuditService.class), limiter);
        HttpServletRequest req = basicRequest("operator", "wrong");
        for (int i = 0; i < 5; i++) {
            // Fresh response per attempt: the delegate commits it.
            ep.commence(req, new MockHttpServletResponse(), new BadCredentialsException("Bad credentials"));
        }
        assertEquals(5, limiter.failureCount("operator|10.0.0.9"));
        assertTrue(limiter.isLockedOut("operator|10.0.0.9"));
    }
}
