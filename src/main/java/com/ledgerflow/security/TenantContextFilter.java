package com.ledgerflow.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * Resolves the request tenant into {@link TenantContextHolder} after
 * authentication (SAAS §10). Sources, in order: the cookie session's
 * selected workspace, the {@code X-Tenant-Id} header (API clients),
 * otherwise nothing (the resolver falls back to the principal's single /
 * default membership). A tenant the caller has no membership in is
 * refused with 404 (no disclosure). Platform-only callers get the
 * explicit no-tenant state so RLS blocks tenant data for them.
 * The holder is always cleared when the request ends.
 */
@Component
public class TenantContextFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        try {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            Object principal = auth == null ? null : auth.getPrincipal();
            if (principal instanceof LedgerFlowPrincipal lf) {
                if (lf.isApiCredential()) {
                    TenantContextHolder.set(lf.getCredentialTenantId());
                } else if (!lf.getPlatformRoles().isEmpty() && lf.getMemberships().isEmpty()) {
                    TenantContextHolder.setNoTenant();
                } else {
                    UUID tenant = null;
                    Object sessionTenant = request.getAttribute(
                        SessionAuthenticationFilter.ATTR_SESSION_TENANT);
                    if (sessionTenant instanceof UUID u) tenant = u;
                    String header = request.getHeader("X-Tenant-Id");
                    if (header != null && !header.isBlank()) {
                        try { tenant = UUID.fromString(header.trim()); }
                        catch (IllegalArgumentException ignored) { }
                    }
                    if (tenant != null) {
                        if (lf.membershipIn(tenant) == null
                                && !lf.getPlatformRoles().contains("PLATFORM_ADMIN")
                                && !lf.getPlatformRoles().contains("PLATFORM_SUPPORT")) {
                            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                            response.setContentType("application/json");
                            response.getWriter().write(
                                "{\"status\":404,\"error\":\"Not Found\",\"message\":\"Tenant not found\"}");
                            return;
                        }
                        TenantContextHolder.set(tenant);
                    }
                }
            }
            chain.doFilter(request, response);
        } finally {
            TenantContextHolder.clear();
        }
    }
}
