package com.ledgerflow.security;

import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Service-layer authorization (SAAS §5.1/§16.2-16.4), without a database. */
class AuthorizationServiceTest {

    private final UUID tenantA = UUID.randomUUID();
    private final UUID tenantB = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private AuthorizationService serviceWithRole(String role, UUID tenantId) {
        TenantMembershipRepository memberships = mock(TenantMembershipRepository.class);
        TenantMembership m = new TenantMembership();
        m.setTenantId(tenantId);
        m.setUserId(userId);
        m.setRole(role);
        m.setStatus("ACTIVE");
        when(memberships.findByTenantIdAndUserId(tenantId, userId))
            .thenReturn(Optional.of(m));
        AuthorizationService service = new AuthorizationService(
            mock(TenantContextResolver.class), mock(TenantRepository.class), memberships);
        LedgerFlowPrincipal principal = LedgerFlowPrincipal.forUser(
            userId, "user", "user@example.com", "User", "hash", true, List.of(),
            List.of(new LedgerFlowPrincipal.MembershipView(tenantId, "a", "A", role, "ACTIVE")));
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        return service;
    }

    @Test
    void managerCanCaptureButAuditorCannotCreate() {
        AuthorizationService manager = serviceWithRole("OPERATIONS_MANAGER", tenantA);
        assertTrue(manager.hasPermission(tenantA, Permissions.PAYMENTS_CAPTURE));

        AuthorizationService auditor = serviceWithRole("AUDITOR", tenantA);
        assertFalse(auditor.hasPermission(tenantA, Permissions.PAYMENTS_CREATE));
        ApiException ex = assertThrows(ApiException.class,
            () -> auditor.requirePermission(tenantA, Permissions.PAYMENTS_CREATE));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void membershipInAnotherTenantGrantsNothingThere() {
        AuthorizationService service = serviceWithRole("OPERATIONS_MANAGER", tenantA);
        // No membership row for tenant B: the mocked repo returns empty there.
        assertFalse(service.hasPermission(tenantB, Permissions.PAYMENTS_READ));
        ApiException ex = assertThrows(ApiException.class,
            () -> service.membershipOrThrow(tenantB));
        // 404, not 403: never reveal whether the tenant exists (SAAS §5.1).
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    @Test
    void roleInTenantADoesNotAffectTenantB() {
        AuthorizationService service = serviceWithRole("AUDITOR", tenantA);
        assertTrue(service.hasPermission(tenantA, Permissions.AUDIT_READ));
        assertFalse(service.hasPermission(tenantB, Permissions.AUDIT_READ));
    }

    @Test
    void systemCallerWithoutSecurityContextIsTrustedForDirectServiceCalls() {
        SecurityContextHolder.clearContext();
        AuthorizationService service = new AuthorizationService(
            mock(TenantContextResolver.class), mock(TenantRepository.class),
            mock(TenantMembershipRepository.class));
        assertTrue(service.hasPermission(tenantA, Permissions.PAYMENTS_CREATE));
        assertTrue(service.isSystemCaller());
    }
}
