package com.ledgerflow.security;

import com.ledgerflow.service.AuditService;
import com.ledgerflow.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.authentication.www.BasicAuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Failed HTTP Basic logins are audit events too (Phase 5, matrix
 * "Logging": failed logins must create audit events).
 *
 * <p>Before this, only the cookie-session login path audited failures
 * (AuthService.login). A wrong password presented as HTTP Basic — the
 * path the artifact site and every API client use — failed with a bare
 * 401 and left no trace, so Basic-auth brute force was invisible.
 * This entry point delegates the 401 response to Spring's
 * BasicAuthenticationEntryPoint and, when a Basic credential was
 * actually presented (as opposed to a request with no Authorization
 * header at all, which is not a login attempt), records a
 * {@code LOGIN_FAILED} audit row and counts the failure in the login
 * rate limiter, so a later cookie login for the same (user, IP) key is
 * locked out.
 *
 * <p>What is recorded: the attempted username only (decoded from the
 * header up to the first colon) and the client IP. The attempted
 * password/secret is never decoded into a string that is stored or
 * logged, and the audit row's entity id is always null, so the row
 * cannot leak whether the account exists (same rule as
 * AuthService.login). Auditing must never break the 401 itself, so
 * failures are swallowed.
 */
@Component
public class BasicAuthFailureAuditEntryPoint implements AuthenticationEntryPoint {

    private final BasicAuthenticationEntryPoint delegate;
    private final AuditService auditService;
    private final LoginRateLimiter rateLimiter;

    public BasicAuthFailureAuditEntryPoint(AuditService auditService,
                                           LoginRateLimiter rateLimiter) {
        this.auditService = auditService;
        this.rateLimiter = rateLimiter;
        this.delegate = new BasicAuthenticationEntryPoint();
        this.delegate.setRealmName("LedgerFlow");
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException authException) throws IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Basic ")) {
            try {
                String decoded = new String(
                    Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                String username = colon >= 0 ? decoded.substring(0, colon) : decoded;
                String ip = AuthService.clientIp(request);
                rateLimiter.recordFailure(username.toLowerCase() + "|" + ip);
                auditService.logRich("LOGIN_FAILED", "AppUser", null,
                    "Failed Basic login for " + username,
                    TenantContextHolder.get(), "DENIED", "INVALID_CREDENTIALS",
                    "{\"ip\":\"" + ip.replace("\\", "").replace("\"", "") + "\"}");
            } catch (RuntimeException ignored) {
                // Auditing a failed login must never break the 401 itself.
            }
        }
        delegate.commence(request, response, authException);
    }
}
