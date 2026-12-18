package com.ledgerflow.security;

import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.MerchantUserAccessRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Merchant scope (SAAS §5.4/§16.3): viewer sees assigned merchants only. */
class MerchantScopeServiceTest {

    private final UUID tenantId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();
    private final UUID merchantA = UUID.randomUUID();
    private final UUID merchantB = UUID.randomUUID();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private MerchantScopeService serviceWithRole(String role, List<UUID> assigned) {
        TenantMembershipRepository memberships = mock(TenantMembershipRepository.class);
        TenantMembership m = new TenantMembership();
        m.setTenantId(tenantId);
        m.setUserId(userId);
        m.setRole(role);
        m.setStatus("ACTIVE");
        when(memberships.findByTenantIdAndUserId(tenantId, userId))
            .thenReturn(Optional.of(m));
        MerchantUserAccessRepository access = mock(MerchantUserAccessRepository.class);
        when(access.findByTenantIdAndMembershipId(tenantId, m.getId()))
            .thenReturn(assigned.stream().map(id -> {
                com.ledgerflow.domain.MerchantUserAccess a =
                    new com.ledgerflow.domain.MerchantUserAccess();
                a.setMerchantId(id);
                return a;
            }).toList());
        LedgerFlowPrincipal principal = LedgerFlowPrincipal.forUser(
            userId, "viewer", "viewer@example.com", "Viewer", "hash", true, List.of(),
            List.of(new LedgerFlowPrincipal.MembershipView(tenantId, "a", "A", role, "ACTIVE")));
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        return new MerchantScopeService(memberships, access);
    }

    @Test
    void viewerCanReadAssignedMerchantButNotUnassigned() {
        MerchantScopeService service = serviceWithRole("MERCHANT_VIEWER", List.of(merchantA));
        assertEquals(Set.of(merchantA), service.assignedMerchantIds(tenantId));
        service.requireMerchantAccess(tenantId, merchantA); // no throw
        ApiException ex = assertThrows(ApiException.class,
            () -> service.requireMerchantAccess(tenantId, merchantB));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    @Test
    void viewerWithNoAssignmentsSeesNothing() {
        MerchantScopeService service = serviceWithRole("MERCHANT_VIEWER", List.of());
        assertTrue(service.assignedMerchantIds(tenantId).isEmpty());
        assertThrows(ApiException.class,
            () -> service.requireMerchantAccess(tenantId, merchantA));
    }

    @Test
    void nonViewerRolesSeeAllMerchantsInTenant() {
        MerchantScopeService service = serviceWithRole("OPERATIONS_MANAGER", List.of());
        assertNull(service.assignedMerchantIds(tenantId));
        service.requireMerchantAccess(tenantId, merchantA);
        service.requireMerchantAccess(tenantId, merchantB);
    }

    @Test
    void systemCallerWithoutPrincipalSeesAll() {
        SecurityContextHolder.clearContext();
        MerchantScopeService service = new MerchantScopeService(
            mock(TenantMembershipRepository.class),
            mock(MerchantUserAccessRepository.class));
        assertNull(service.assignedMerchantIds(tenantId));
    }
}
