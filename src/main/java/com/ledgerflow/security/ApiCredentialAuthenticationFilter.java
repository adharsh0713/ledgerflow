package com.ledgerflow.security;

import com.ledgerflow.domain.ApiCredential;
import com.ledgerflow.repository.ApiCredentialRepository;
import com.ledgerflow.service.IdempotencyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

/**
 * Merchant-scoped API credential authentication (SAAS §3.4). HTTP Basic
 * with username {@code ak_<public id>} and the credential secret as the
 * password. Validates the SHA-256 hash of the presented secret; a
 * revoked credential authenticates nothing. This runs before the normal
 * Basic filter so human Basic logins (operator/auditor/merchant) are
 * unaffected. The artifact site keeps using HTTP Basic with the operator
 * login, which never starts with {@code ak_}.
 */
@Component
public class ApiCredentialAuthenticationFilter extends OncePerRequestFilter {

    private final ApiCredentialRepository credentialRepository;

    public ApiCredentialAuthenticationFilter(ApiCredentialRepository credentialRepository) {
        this.credentialRepository = credentialRepository;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Basic ")
                && SecurityContextHolder.getContext().getAuthentication() == null) {
            try {
                String decoded = new String(
                    Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                String username = colon >= 0 ? decoded.substring(0, colon) : decoded;
                String secret = colon >= 0 ? decoded.substring(colon + 1) : "";
                if (username.startsWith("ak_")) {
                    ApiCredential cred = credentialRepository.findByPublicId(username).orElse(null);
                    if (cred != null && "ACTIVE".equals(cred.getStatus())
                            && IdempotencyService.sha256Hex(secret).equals(cred.getSecretHash())) {
                        List<String> scopes = List.of(cred.getScopes().split(","));
                        LedgerFlowPrincipal principal = LedgerFlowPrincipal.forApiCredential(
                            cred.getTenantId(), cred.getMerchantId(), scopes, cred.getPublicId());
                        UsernamePasswordAuthenticationToken auth =
                            new UsernamePasswordAuthenticationToken(
                                principal, null, principal.getAuthorities());
                        SecurityContextHolder.getContext().setAuthentication(auth);
                        cred.setLastUsedAt(Instant.now());
                        credentialRepository.save(cred);
                    }
                }
            } catch (IllegalArgumentException ignored) {
                // Malformed Basic header: fall through to normal Basic auth.
            }
        }
        chain.doFilter(request, response);
    }
}
