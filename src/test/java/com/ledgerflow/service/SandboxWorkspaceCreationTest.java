package com.ledgerflow.service;

import com.ledgerflow.domain.LedgerAccount;
import com.ledgerflow.domain.Tenant;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.mail.MailService;
import com.ledgerflow.repository.ApiCredentialRepository;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.LedgerAccountRepository;
import com.ledgerflow.repository.MerchantRepository;
import com.ledgerflow.repository.MerchantUserAccessRepository;
import com.ledgerflow.repository.TenantEntitlementRepository;
import com.ledgerflow.repository.TenantInvitationRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.LedgerFlowPrincipal;
import com.ledgerflow.security.TenantContextResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * LF-001: a sandbox-issued session must not create a persistent real
 * workspace. The sandbox operator's only membership is in a sandbox
 * tenant; that caller gets 403, while a user with an ACTIVE real
 * membership (or a platform admin) can still create workspaces.
 */
class SandboxWorkspaceCreationTest {

    private final UUID userId = UUID.randomUUID();
    private final TenantRepository tenants = mock(TenantRepository.class);
    private final TenantMembershipRepository memberships =
        mock(TenantMembershipRepository.class);
    private final LedgerAccountRepository accounts = mock(LedgerAccountRepository.class);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private TenantAdminService service() {
        return new TenantAdminService(tenants, memberships,
            mock(TenantInvitationRepository.class), mock(AppUserRepository.class),
            mock(MerchantUserAccessRepository.class), mock(MerchantRepository.class),
            mock(TenantEntitlementRepository.class), mock(ApiCredentialRepository.class),
            accounts, mock(TenantContextResolver.class), mock(AuthorizationService.class),
            mock(AuditService.class), mock(AuthService.class),
            mock(PasswordEncoder.class), mock(MailService.class));
    }

    private void authenticate(List<String> platformRoles) {
        LedgerFlowPrincipal principal = LedgerFlowPrincipal.forUser(
            userId, "sandbox-abc", "sandbox-abc@example.com", "Sandbox", "hash", true,
            platformRoles, List.of());
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                principal, null, principal.getAuthorities()));
    }

    private Tenant tenant(boolean sandbox) {
        Tenant t = new Tenant();
        t.setId(UUID.randomUUID());
        t.setSlug(sandbox ? "sandbox-abc" : "real-workspace");
        t.setName("Workspace");
        t.setSandbox(sandbox);
        return t;
    }

    private TenantMembership membership(UUID tenantId, String status) {
        TenantMembership m = new TenantMembership();
        m.setTenantId(tenantId);
        m.setUserId(userId);
        m.setRole("OPERATIONS_MANAGER");
        m.setStatus(status);
        return m;
    }

    @Test
    void sandboxOnlyUserCannotCreateWorkspace() {
        authenticate(List.of());
        Tenant sandbox = tenant(true);
        when(memberships.findByUserId(userId))
            .thenReturn(List.of(membership(sandbox.getId(), "ACTIVE")));
        when(tenants.findById(sandbox.getId())).thenReturn(Optional.of(sandbox));

        ApiException ex = assertThrows(ApiException.class, () -> service()
            .createTenant("escape-attempt", "Escape", "Asia/Kolkata", null));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        verify(tenants, never()).save(any());
    }

    @Test
    void apiCredentialCannotCreateWorkspace() {
        LedgerFlowPrincipal principal = LedgerFlowPrincipal.forApiCredential(
            UUID.randomUUID(), UUID.randomUUID(), List.of("payments:write"), "ak_test");
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                principal, null, principal.getAuthorities()));

        ApiException ex = assertThrows(ApiException.class, () -> service()
            .createTenant("escape-attempt", "Escape", "Asia/Kolkata", null));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        verify(tenants, never()).save(any());
    }

    @Test
    void userWithRealMembershipCanStillCreateWorkspace() {
        authenticate(List.of());
        Tenant real = tenant(false);
        when(memberships.findByUserId(userId))
            .thenReturn(List.of(membership(real.getId(), "ACTIVE")));
        when(tenants.findById(real.getId())).thenReturn(Optional.of(real));
        when(tenants.findBySlug("second-workspace")).thenReturn(Optional.empty());
        when(tenants.save(any())).thenAnswer(i -> {
            Tenant t = i.getArgument(0);
            if (t.getId() == null) t.setId(UUID.randomUUID());
            return t;
        });
        when(accounts.findByTenantIdAndCode(any(), any()))
            .thenReturn(Optional.of(new LedgerAccount()));

        var created = service().createTenant(
            "second-workspace", "Second", "Asia/Kolkata", null);
        assertEquals("second-workspace", created.slug());
    }
}
