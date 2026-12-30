package com.ledgerflow.security;

import com.ledgerflow.domain.Tenant;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Service-layer authorization (SAAS §5, §10). Every protected service
 * method calls this; controllers' {@code @PreAuthorize} annotations are
 * only a coarse first gate. Evaluation order follows SAAS §5.1:
 * authentication → membership → tenant state → role permission.
 *
 * <p>Callers with NO security context at all (direct service calls from
 * tests and internal jobs) are treated as trusted system callers: HTTP
 * requests always carry a principal, so this path is unreachable over
 * HTTP. It exists so the business services stay usable from batch/test
 * code without a fake login.
 */
@Service
public class AuthorizationService {

    private final TenantContextResolver resolver;
    private final TenantRepository tenantRepository;
    private final TenantMembershipRepository membershipRepository;

    public AuthorizationService(TenantContextResolver resolver,
                                TenantRepository tenantRepository,
                                TenantMembershipRepository membershipRepository) {
        this.resolver = resolver;
        this.tenantRepository = tenantRepository;
        this.membershipRepository = membershipRepository;
    }

    /** True when the call has no authenticated principal (system / test). */
    public boolean isSystemCaller() {
        return TenantContextResolver.currentPrincipal() == null;
    }

    public LedgerFlowPrincipal principal() {
        return TenantContextResolver.currentPrincipal();
    }

    /** Active membership of the current principal in the given tenant. */
    public TenantMembership membershipOrThrow(UUID tenantId) {
        LedgerFlowPrincipal principal = TenantContextResolver.currentPrincipal();
        if (principal == null) return null;
        if (principal.isApiCredential()) {
            if (!tenantId.equals(principal.getCredentialTenantId())) {
                throw ApiException.notFound("Tenant");
            }
            return null;
        }
        return membershipRepository.findByTenantIdAndUserId(tenantId, principal.getUserId())
            .filter(TenantMembership::isActive)
            .orElseThrow(() -> ApiException.notFound("Tenant"));
    }

    public boolean hasPermission(UUID tenantId, String permission) {
        LedgerFlowPrincipal principal = TenantContextResolver.currentPrincipal();
        if (principal == null) return true; // system caller (see class javadoc)
        if (principal.isApiCredential()) {
            return tenantId.equals(principal.getCredentialTenantId())
                && principal.getCredentialScopes().contains(permission);
        }
        TenantMembership m = membershipRepository
            .findByTenantIdAndUserId(tenantId, principal.getUserId())
            .filter(TenantMembership::isActive).orElse(null);
        if (m == null) return false;
        return Permissions.roleHas(m.getRole(), permission);
    }

    public void requirePermission(UUID tenantId, String permission) {
        if (!hasPermission(tenantId, permission)) {
            throw new ApiException(HttpStatus.FORBIDDEN,
                "Forbidden: this role may not perform this operation");
        }
    }

    /** Writes are blocked for SUSPENDED / CLOSED tenants (SAAS §7.4)
     *  and for expired demo sandboxes (V10). */
    public void requireWritesAllowed(UUID tenantId) {
        Tenant tenant = tenantRepository.findById(tenantId)
            .orElseThrow(() -> ApiException.notFound("Tenant"));
        if (tenant.isExpiredSandbox(java.time.Instant.now())) {
            throw ApiException.forbidden(
                "This demo sandbox has expired; start a new demo to keep exploring");
        }
        if (!tenant.writesAllowed()) {
            throw ApiException.forbidden("Tenant " + tenant.getStatus() + " is read-only");
        }
    }

    /**
     * Row cap inside a demo sandbox tenant (V10, {@link SandboxLimits}):
     * creation paths call this with their current row count before
     * inserting. A no-op for real tenants — their bounds are the
     * entitlement limits, not the sandbox caps.
     */
    public void requireSandboxCapacity(UUID tenantId, String resource,
                                       long currentCount, long limit) {
        Tenant tenant = tenantRepository.findById(tenantId).orElse(null);
        if (tenant != null && tenant.isSandbox() && currentCount >= limit) {
            throw ApiException.conflict(
                "Demo sandbox limit reached: at most " + limit + " " + resource
                    + " per sandbox");
        }
    }

    public void requireWrite(UUID tenantId, String permission) {
        requirePermission(tenantId, permission);
        requireWritesAllowed(tenantId);
    }

    public void requirePlatformRole(String role) {
        LedgerFlowPrincipal principal = TenantContextResolver.currentPrincipal();
        if (principal == null) return; // system caller
        if (!principal.getPlatformRoles().contains(role)) {
            throw ApiException.forbidden("Forbidden: platform role required");
        }
    }

    public void requireAnyPlatformRole() {
        LedgerFlowPrincipal principal = TenantContextResolver.currentPrincipal();
        if (principal == null) return;
        if (principal.getPlatformRoles().isEmpty()) {
            throw ApiException.forbidden("Forbidden: platform role required");
        }
    }

    /** Current user's role in the resolved tenant (null for system callers). */
    public String currentRole(UUID tenantId) {
        TenantMembership m = membershipOrThrow(tenantId);
        return m == null ? null : m.getRole();
    }
}
