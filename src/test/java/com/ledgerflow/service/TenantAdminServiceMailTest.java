package com.ledgerflow.service;

import com.ledgerflow.domain.TenantInvitation;
import com.ledgerflow.dto.AuthDtos.InvitationCreated;
import com.ledgerflow.mail.MailProperties;
import com.ledgerflow.mail.MailProvider;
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
import com.ledgerflow.security.TenantContextResolver;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Invitation emails: creation and resend go through
 * the mail provider, and the accept URL in the response is the real
 * console accept page — not the old {@code /accept-invitation/<token>}
 * path, which no console route ever served.
 */
class TenantAdminServiceMailTest {

    private final UUID tenantId = UUID.randomUUID();

    private TenantAdminService service(MailService mail,
                                       TenantInvitationRepository invitations) {
        AuthorizationService authz = mock(AuthorizationService.class);
        when(authz.currentRole(tenantId)).thenReturn("TENANT_OWNER");
        return new TenantAdminService(
            mock(TenantRepository.class),
            mock(TenantMembershipRepository.class),
            invitations,
            mock(AppUserRepository.class),
            mock(MerchantUserAccessRepository.class),
            mock(MerchantRepository.class),
            mock(TenantEntitlementRepository.class),
            mock(ApiCredentialRepository.class),
            mock(LedgerAccountRepository.class),
            mock(TenantContextResolver.class),
            authz,
            mock(AuditService.class),
            mock(AuthService.class),
            mock(PasswordEncoder.class),
            mail);
    }

    private MailService realMailService(MailProvider provider) {
        MailProperties props = new MailProperties();
        props.setBaseUrl("https://ledgerflow.antideploy.app");
        return new MailService(provider, props);
    }

    private TenantInvitationRepository savingInvitations() {
        TenantInvitationRepository invitations = mock(TenantInvitationRepository.class);
        // JPA would assign the id in @PrePersist; the mock must do it,
        // or invite()'s audit line (invitation.getId().toString())
        // throws NPE on the null id.
        when(invitations.save(any())).thenAnswer(i -> {
            TenantInvitation inv = i.getArgument(0);
            if (inv.getId() == null) inv.setId(UUID.randomUUID());
            return inv;
        });
        return invitations;
    }

    @Test
    void inviteEmailsTheInvitationAndReturnsTheWorkingAcceptLink() {
        MailProvider provider = mock(MailProvider.class);
        InvitationCreated created = service(realMailService(provider), savingInvitations())
            .invite(tenantId, "new@example.com", "OPERATIONS_MANAGER", null);
        // The emailed token is the one in the accept link: the body
        // must contain exactly the link the response carries.
        org.mockito.ArgumentCaptor<MailProvider.EmailMessage> sent =
            org.mockito.ArgumentCaptor.forClass(MailProvider.EmailMessage.class);
        verify(provider).send(sent.capture());
        assertEquals("new@example.com", sent.getValue().to());
        assertEquals("invitation", sent.getValue().template());
        assertTrue(created.acceptUrl().startsWith(
            "https://ledgerflow.antideploy.app/login.html?invite="), created.acceptUrl());
        assertTrue(sent.getValue().textBody().contains(created.acceptUrl()),
            "the emailed link and the response link must be the same link");
        assertEquals("new@example.com", created.invitation().email());
    }

    @Test
    void resendEmailsANewLinkForThePendingInvitation() {
        TenantInvitation invitation = new TenantInvitation();
        invitation.setTenantId(tenantId);
        invitation.setEmail("new@example.com");
        invitation.setRole("AUDITOR");
        invitation.setTokenHash("old-hash");
        invitation.setExpiresAt(Instant.now().plusSeconds(3600));
        TenantInvitationRepository invitations = savingInvitations();
        UUID invitationId = UUID.randomUUID();
        when(invitations.findById(invitationId)).thenReturn(Optional.of(invitation));
        MailProvider provider = mock(MailProvider.class);
        InvitationCreated created = service(realMailService(provider), invitations)
            .resendInvitation(tenantId, invitationId);
        verify(provider).send(any());
        assertTrue(created.acceptUrl().startsWith(
            "https://ledgerflow.antideploy.app/login.html?invite="), created.acceptUrl());
        assertTrue(created.acceptUrl().length()
            > "https://ledgerflow.antideploy.app/login.html?invite=".length(),
            "the resent link must carry a fresh token");
    }

    @Test
    void inviteStillReturnsWhenMailFails() {
        MailProvider provider = mock(MailProvider.class);
        doThrow(new org.springframework.mail.MailSendException("SMTP down"))
            .when(provider).send(any());
        InvitationCreated created = service(realMailService(provider), savingInvitations())
            .invite(tenantId, "new@example.com", "OPERATIONS_MANAGER", null);
        // Best-effort: the invitation exists and the inviter can hand
        // the link over from the response instead.
        assertNotNull(created);
        assertTrue(created.acceptUrl().startsWith(
            "https://ledgerflow.antideploy.app/login.html?invite="), created.acceptUrl());
        assertEquals("new@example.com", created.invitation().email());
    }
}
