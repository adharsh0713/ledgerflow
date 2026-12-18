package com.ledgerflow.security;

import com.ledgerflow.domain.Tenant;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Resolves the tenant for a request (SAAS §10 step 2-3) and the current
 * principal. The tenant is NEVER trusted from a request body: it comes
 * from the session / X-Tenant-Id header via {@code TenantContextFilter},
 * validated here against the user's memberships.
 *
 * <p>Resolution order: explicit holder value (set by the filter from the
 * session or header) → the principal's single membership → the principal's
 * default-tenant membership → the seeded default tenant for callers with
 * no security context at all (direct service calls from tests / internal
 * jobs; HTTP requests always have a principal). A principal with no
 * membership in the resolved tenant is denied.
 */
@Component
public class TenantContextResolver {

    public static final UUID DEFAULT_TENANT_ID = TenantContextHolder.DEFAULT_TENANT_ID;

    private final TenantRepository tenantRepository;
    private final TenantMembershipRepository membershipRepository;

    public TenantContextResolver(TenantRepository tenantRepository,
                                 TenantMembershipRepository membershipRepository) {
        this.tenantRepository = tenantRepository;
        this.membershipRepository = membershipRepository;
    }

    /** Current principal, or null for system / unauthenticated callers. */
    public static LedgerFlowPrincipal currentPrincipal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) return null;
        Object p = auth.getPrincipal();
        return p instanceof LedgerFlowPrincipal lf ? lf : null;
    }

    /** Current principal's username/email for audit display, or "system". */
    public static String currentActorName() {
        LedgerFlowPrincipal p = currentPrincipal();
        if (p != null) return p.isApiCredential() ? p.getUsername() : p.getUsername();
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getName())
            ? auth.getName() : "system";
    }

    /** Resolve the tenant for the current call, validating membership. */
    public UUID resolveTenantId() {
        if (TenantContextHolder.isNoTenant()) {
            throw ApiException.notFound("Tenant");
        }
        UUID holder = TenantContextHolder.getRaw();
        LedgerFlowPrincipal principal = currentPrincipal();
        if (principal != null && principal.isApiCredential()) {
            UUID t = principal.getCredentialTenantId();
            if (holder != null && !TenantContextHolder.NO_TENANT.equals(holder) && !holder.equals(t)) {
                throw ApiException.notFound("Tenant");
            }
            return t;
        }
        if (holder != null) {
            return requireMembership(holder, principal);
        }
        if (principal == null) {
            return DEFAULT_TENANT_ID;
        }
        // No explicit tenant: single membership wins; otherwise the default
        // tenant if the user belongs to it; otherwise the first membership.
        var memberships = principal.getMemberships().stream()
            .filter(m -> "ACTIVE".equals(m.status())).toList();
        if (memberships.size() == 1) return memberships.get(0).tenantId();
        var def = principal.membershipIn(DEFAULT_TENANT_ID);
        if (def != null) return DEFAULT_TENANT_ID;
        if (!memberships.isEmpty()) return memberships.get(0).tenantId();
        throw ApiException.forbidden("No tenant membership for this user");
    }

    private UUID requireMembership(UUID tenantId, LedgerFlowPrincipal principal) {
        if (principal == null) return tenantId;
        if (principal.getPlatformRoles().contains("PLATFORM_ADMIN")
                || principal.getPlatformRoles().contains("PLATFORM_SUPPORT")) {
            // Platform staff may resolve a tenant for metadata reads only;
            // business services re-check permissions, so this is not a grant.
            return tenantId;
        }
        if (principal.membershipIn(tenantId) == null) {
            // Do not reveal whether the tenant exists: 404, not 403 (SAAS §5.1).
            throw ApiException.notFound("Tenant");
        }
        return tenantId;
    }

    /** Validate the caller may act in the given tenant and pin the holder to it. */
    public UUID useTenant(UUID tenantId) {
        UUID resolved = requireMembership(tenantId, currentPrincipal());
        TenantContextHolder.set(resolved);
        return resolved;
    }

    public Tenant resolveTenant() {
        return tenantRepository.findById(resolveTenantId())
            .orElseThrow(() -> ApiException.notFound("Tenant"));
    }

    /** Active membership of the current principal in the resolved tenant. */
    public TenantMembership currentMembership() {
        UUID tenantId = resolveTenantId();
        LedgerFlowPrincipal principal = currentPrincipal();
        if (principal == null) return null;
        return membershipRepository.findByTenantIdAndUserId(tenantId, principal.getUserId())
            .filter(TenantMembership::isActive)
            .orElseThrow(() -> ApiException.notFound("Tenant"));
    }

    /** The tenant's refund-approval threshold (paise), default 500000. */
    public long refundApprovalThresholdPaise() {
        return resolveTenant().getRefundApprovalThresholdPaise();
    }
}
