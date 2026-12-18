package com.ledgerflow.security;

import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.MerchantUserAccessRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Merchant scope (SAAS §5.4). A Merchant Viewer may only see merchants
 * explicitly assigned to their membership; every other tenant role sees
 * all merchants in the tenant. Scope is verified on EVERY backend
 * request — hiding a merchant in a dropdown is not access control.
 */
@Service
public class MerchantScopeService {

    private final TenantMembershipRepository membershipRepository;
    private final MerchantUserAccessRepository accessRepository;

    public MerchantScopeService(TenantMembershipRepository membershipRepository,
                                MerchantUserAccessRepository accessRepository) {
        this.membershipRepository = membershipRepository;
        this.accessRepository = accessRepository;
    }

    /** True when the current caller is a Merchant Viewer in this tenant. */
    public boolean isMerchantViewer(UUID tenantId) {
        LedgerFlowPrincipal principal = TenantContextResolver.currentPrincipal();
        if (principal == null) return false;
        if (principal.isApiCredential()) return true;
        TenantMembership m = membershipRepository
            .findByTenantIdAndUserId(tenantId, principal.getUserId())
            .filter(TenantMembership::isActive).orElse(null);
        return m != null && "MERCHANT_VIEWER".equals(m.getRole());
    }

    /**
     * Merchant ids the caller may access in this tenant, or null for
     * "all merchants in the tenant" (non-viewer roles, system callers).
     * An API credential may access exactly its one merchant.
     */
    public Set<UUID> assignedMerchantIds(UUID tenantId) {
        LedgerFlowPrincipal principal = TenantContextResolver.currentPrincipal();
        if (principal == null) return null;
        if (principal.isApiCredential()) {
            return tenantId.equals(principal.getCredentialTenantId())
                ? Set.of(principal.getCredentialMerchantId()) : Set.of();
        }
        TenantMembership m = membershipRepository
            .findByTenantIdAndUserId(tenantId, principal.getUserId())
            .filter(TenantMembership::isActive).orElse(null);
        if (m == null) return Set.of();
        if (!"MERCHANT_VIEWER".equals(m.getRole())) return null;
        return accessRepository.findByTenantIdAndMembershipId(tenantId, m.getId()).stream()
            .map(a -> a.getMerchantId()).collect(Collectors.toSet());
    }

    /** Deny (404, no disclosure) when the merchant is outside the caller's scope. */
    public void requireMerchantAccess(UUID tenantId, UUID merchantId) {
        Set<UUID> allowed = assignedMerchantIds(tenantId);
        if (allowed != null && !allowed.contains(merchantId)) {
            throw ApiException.notFound("Merchant " + merchantId);
        }
    }

    /** Filter a tenant-wide list down to the caller's merchant scope. */
    public <T> List<T> filterByMerchantScope(UUID tenantId, List<T> items,
                                             java.util.function.Function<T, UUID> merchantOf) {
        Set<UUID> allowed = assignedMerchantIds(tenantId);
        if (allowed == null) return items;
        return items.stream().filter(i -> allowed.contains(merchantOf.apply(i))).toList();
    }

    /** Guard used by write paths: merchant viewers and auditors never write. */
    public void requireNotReadOnlyViewer(UUID tenantId) {
        if (isMerchantViewer(tenantId)) {
            throw new ApiException(HttpStatus.FORBIDDEN,
                "Forbidden: merchant viewers are read-only");
        }
    }
}
