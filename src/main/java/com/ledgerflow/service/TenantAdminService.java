package com.ledgerflow.service;

import com.ledgerflow.domain.ApiCredential;
import com.ledgerflow.domain.AppUser;
import com.ledgerflow.domain.LedgerAccount;
import com.ledgerflow.domain.MerchantUserAccess;
import com.ledgerflow.domain.Tenant;
import com.ledgerflow.domain.TenantEntitlement;
import com.ledgerflow.domain.TenantInvitation;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.dto.AuthDtos.ApiCredentialCreated;
import com.ledgerflow.dto.AuthDtos.ApiCredentialView;
import com.ledgerflow.dto.AuthDtos.InvitationCreated;
import com.ledgerflow.dto.AuthDtos.InvitationView;
import com.ledgerflow.dto.AuthDtos.MemberView;
import com.ledgerflow.dto.AuthDtos.PlanView;
import com.ledgerflow.dto.AuthDtos.TenantResponse;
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
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextResolver;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * Workspace administration (SaaS-5, SAAS §7/§11): tenant creation and
 * lifecycle, invitations, membership role/disable, merchant-user
 * assignment, API credentials, plan/entitlement metadata. All changes
 * are audited (SAAS §12). Role assignment is allowlisted: a Tenant Admin
 * can never assign TENANT_OWNER or a platform role (SAAS §16.4).
 */
@Service
public class TenantAdminService {

    private static final org.slf4j.Logger log =
        org.slf4j.LoggerFactory.getLogger(TenantAdminService.class);

    private static final Duration INVITATION_TTL = Duration.ofDays(7);
    private static final List<String> ASSIGNABLE_BY_ADMIN = List.of(
        "TENANT_ADMIN", "OPERATIONS_MANAGER", "OPERATIONS_OPERATOR",
        "RECONCILIATION_OPERATOR", "AUDITOR", "MERCHANT_VIEWER");
    private static final List<String> ASSIGNABLE_BY_OWNER = List.of(
        "TENANT_OWNER", "TENANT_ADMIN", "OPERATIONS_MANAGER", "OPERATIONS_OPERATOR",
        "RECONCILIATION_OPERATOR", "AUDITOR", "MERCHANT_VIEWER");

    private final TenantRepository tenantRepository;
    private final TenantMembershipRepository membershipRepository;
    private final TenantInvitationRepository invitationRepository;
    private final AppUserRepository userRepository;
    private final MerchantUserAccessRepository accessRepository;
    private final MerchantRepository merchantRepository;
    private final TenantEntitlementRepository entitlementRepository;
    private final ApiCredentialRepository credentialRepository;
    private final LedgerAccountRepository accountRepository;
    private final TenantContextResolver resolver;
    private final AuthorizationService authz;
    private final AuditService auditService;
    private final AuthService authService;
    private final PasswordEncoder passwordEncoder;
    private final MailService mailService;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    public TenantAdminService(TenantRepository tenantRepository,
                              TenantMembershipRepository membershipRepository,
                              TenantInvitationRepository invitationRepository,
                              AppUserRepository userRepository,
                              MerchantUserAccessRepository accessRepository,
                              MerchantRepository merchantRepository,
                              TenantEntitlementRepository entitlementRepository,
                              ApiCredentialRepository credentialRepository,
                              LedgerAccountRepository accountRepository,
                              TenantContextResolver resolver,
                              AuthorizationService authz,
                              AuditService auditService,
                              AuthService authService,
                              PasswordEncoder passwordEncoder,
                              MailService mailService) {
        this.tenantRepository = tenantRepository;
        this.membershipRepository = membershipRepository;
        this.invitationRepository = invitationRepository;
        this.userRepository = userRepository;
        this.accessRepository = accessRepository;
        this.merchantRepository = merchantRepository;
        this.entitlementRepository = entitlementRepository;
        this.credentialRepository = credentialRepository;
        this.accountRepository = accountRepository;
        this.resolver = resolver;
        this.authz = authz;
        this.auditService = auditService;
        this.authService = authService;
        this.passwordEncoder = passwordEncoder;
        this.mailService = mailService;
    }

    // ------------------------------------------------------------- tenants
    @Transactional
    public TenantResponse createTenant(String slug, String name, String timezone,
                                       String contactEmail) {
        requireWorkspaceCreationAllowed();
        return createTenantInternal(slug, name, timezone, contactEmail, false, null);
    }

    /**
     * LF-001: a sandbox-issued session must not escape the demo bounds
     * by minting a persistent real workspace (and becoming its
     * TENANT_OWNER). The sandbox operator's only membership is in a
     * sandbox tenant, so creation is rejected when the caller holds a
     * sandbox membership and no ACTIVE membership in a real tenant.
     * Merchant-scoped API credentials can never create workspaces.
     * Callers with no principal are internal system paths (fixtures,
     * platform provisioning) and are unaffected; the HTTP endpoint
     * always carries an authenticated principal. Memberships are read
     * from the database, not the principal snapshot, so a stale
     * session cannot smuggle a since-revoked real membership.
     */
    private void requireWorkspaceCreationAllowed() {
        var principal = TenantContextResolver.currentPrincipal();
        if (principal == null) return;
        if (principal.isApiCredential()) {
            throw ApiException.forbidden(
                "API credentials cannot create workspaces");
        }
        if (principal.getPlatformRoles().contains("PLATFORM_ADMIN")) return;
        if (principal.getUserId() == null) return;
        boolean hasSandboxMembership = false;
        boolean hasRealMembership = false;
        for (TenantMembership membership
                : membershipRepository.findByUserId(principal.getUserId())) {
            Tenant tenant = tenantRepository.findById(membership.getTenantId())
                .orElse(null);
            if (tenant == null) continue;
            if (tenant.isSandbox()) {
                hasSandboxMembership = true;
            } else if ("ACTIVE".equals(membership.getStatus())) {
                hasRealMembership = true;
            }
        }
        if (hasSandboxMembership && !hasRealMembership) {
            throw ApiException.forbidden(
                "Demo sandbox sessions cannot create workspaces");
        }
    }

    /**
     * Per-visitor demo sandbox tenant (V10): same creation path as a
     * real tenant (entitlement row, chart of accounts, audit), but
     * flagged is_sandbox with an expiry at insert time — the flag is
     * immutable afterwards (DB trigger), so it must be set here, on
     * the INSERT, never by a later update. No owner membership is
     * added for the caller: SandboxService creates the sandbox's own
     * operator user and membership. The caller must therefore run
     * with no authenticated principal (SandboxService clears the
     * security context), or the visitor's real account would become
     * TENANT_OWNER of the sandbox.
     */
    @Transactional
    public TenantResponse createSandboxTenant(String slug, String name, Instant expiresAt) {
        return createTenantInternal(slug, name, "Asia/Kolkata", null, true, expiresAt);
    }

    private TenantResponse createTenantInternal(String slug, String name, String timezone,
                                                String contactEmail, boolean sandbox,
                                                Instant expiresAt) {
        var principal = TenantContextResolver.currentPrincipal();
        String cleanSlug = slug.toLowerCase().replaceAll("[^a-z0-9-]", "-");
        if (tenantRepository.findBySlug(cleanSlug).isPresent()) {
            throw ApiException.conflict("Workspace slug already taken: " + cleanSlug);
        }
        Tenant tenant = new Tenant();
        tenant.setSlug(cleanSlug);
        tenant.setName(name);
        tenant.setStatus("ACTIVE");
        tenant.setTimezone(timezone == null || timezone.isBlank() ? "Asia/Kolkata" : timezone);
        tenant.setContactEmail(contactEmail);
        tenant.setSandbox(sandbox);
        tenant.setExpiresAt(expiresAt);
        tenant = tenantRepository.save(tenant);
        TenantEntitlement ent = new TenantEntitlement();
        ent.setTenantId(tenant.getId());
        entitlementRepository.save(ent);
        seedChartOfAccounts(tenant.getId());
        if (principal != null && principal.getUserId() != null) {
            TenantMembership owner = new TenantMembership();
            owner.setTenantId(tenant.getId());
            owner.setUserId(principal.getUserId());
            owner.setRole("TENANT_OWNER");
            membershipRepository.save(owner);
        }
        auditService.logRich("TENANT_CREATED", "Tenant", tenant.getId().toString(),
            "Tenant " + tenant.getName() + " (" + cleanSlug + ") created",
            tenant.getId(), "SUCCESS", null, null);
        return toResponse(tenant);
    }

    /** Every tenant gets its own copy of the 4-account chart (V2 seed). */
    @Transactional
    public void seedChartOfAccounts(UUID tenantId) {
        // ledger_accounts is RLS-protected and the caller may have no
        // tenant context (platform tenant creation) or another tenant's:
        // pin the GUC to the tenant being seeded, transaction-locally.
        if (entityManager != null) {
            try {
                entityManager.createNativeQuery(
                        "SELECT set_config('app.tenant_id', ?1, true)")
                    .setParameter(1, tenantId.toString())
                    .getSingleResult();
            } catch (RuntimeException ignored) {
                // No active transaction / test double: checkout GUC applies.
            }
        }
        String[][] chart = {
            {"1000", "Processor Receivable", "ASSET"},
            {"2000", "Merchant Payable", "LIABILITY"},
            {"3000", "Fee Revenue", "REVENUE"},
            {"4000", "Settlement Clearing", "LIABILITY"}};
        for (String[] row : chart) {
            if (accountRepository.findByTenantIdAndCode(tenantId, row[0]).isPresent()) continue;
            LedgerAccount account = new LedgerAccount();
            account.setTenantId(tenantId);
            account.setCode(row[0]);
            account.setName(row[1]);
            account.setType(com.ledgerflow.domain.AccountType.valueOf(row[2]));
            accountRepository.save(account);
        }
    }

    @Transactional(readOnly = true)
    public TenantResponse getTenant(UUID tenantId) {
        resolver.useTenant(tenantId);
        authz.requirePermission(tenantId, Permissions.TENANT_READ);
        return toResponse(tenantOrThrow(tenantId));
    }

    @Transactional
    public TenantResponse updateTenant(UUID tenantId, String name, String timezone,
                                       String contactEmail, Long refundThreshold,
                                       String status) {
        resolver.useTenant(tenantId);
        authz.requirePermission(tenantId, Permissions.TENANT_UPDATE);
        Tenant tenant = tenantOrThrow(tenantId);
        if (name != null && !name.isBlank()) tenant.setName(name);
        if (timezone != null && !timezone.isBlank()) tenant.setTimezone(timezone);
        if (contactEmail != null) tenant.setContactEmail(contactEmail);
        if (refundThreshold != null && refundThreshold > 0) {
            tenant.setRefundApprovalThresholdPaise(refundThreshold);
        }
        if (status != null) {
            // Tenant status is a platform decision, never a tenant-admin one.
            authz.requirePlatformRole("PLATFORM_ADMIN");
            tenant.setStatus(status);
            auditService.logRich("TENANT_STATUS_CHANGED", "Tenant", tenantId.toString(),
                "Tenant status -> " + status, tenantId, "SUCCESS", null, null);
        }
        tenant = tenantRepository.save(tenant);
        auditService.logRich("TENANT_UPDATED", "Tenant", tenantId.toString(),
            "Tenant profile updated", tenantId, "SUCCESS", null, null);
        return toResponse(tenant);
    }

    public List<TenantResponse> listTenantsForPlatform() {
        authz.requirePlatformRole("PLATFORM_ADMIN");
        return tenantRepository.findAll().stream().map(this::toResponse).toList();
    }

    @Transactional
    public TenantResponse setTenantStatus(UUID tenantId, String status) {
        authz.requirePlatformRole("PLATFORM_ADMIN");
        Tenant tenant = tenantOrThrow(tenantId);
        if (!List.of("TRIAL", "ACTIVE", "PAST_DUE", "SUSPENDED", "CLOSED").contains(status)) {
            throw ApiException.badRequest("Unknown tenant status: " + status);
        }
        tenant.setStatus(status);
        tenant = tenantRepository.save(tenant);
        auditService.logRich("TENANT_STATUS_CHANGED", "Tenant", tenantId.toString(),
            "Tenant status -> " + status, tenantId, "SUCCESS", null, null);
        return toResponse(tenant);
    }

    // ------------------------------------------------------------- members
    @Transactional(readOnly = true)
    public List<MemberView> listMembers(UUID tenantId) {
        resolver.useTenant(tenantId);
        authz.requirePermission(tenantId, Permissions.MEMBERS_READ);
        return membershipRepository.findByTenantId(tenantId).stream().map(m -> {
            AppUser user = userRepository.findById(m.getUserId()).orElse(null);
            List<UUID> merchants = accessRepository
                .findByTenantIdAndMembershipId(tenantId, m.getId())
                .stream().map(MerchantUserAccess::getMerchantId).toList();
            return new MemberView(m.getId(), m.getUserId(),
                user == null ? null : user.getUsername(),
                user == null ? null : user.getEmail(),
                user == null ? null : user.getDisplayName(),
                m.getRole(), m.getStatus(), merchants, m.getCreatedAt());
        }).toList();
    }

    @Transactional
    public InvitationCreated invite(UUID tenantId, String email, String role,
                                    List<UUID> merchantIds) {
        resolver.useTenant(tenantId);
        authz.requireWrite(tenantId, Permissions.MEMBERS_INVITE);
        String callerRole = authz.currentRole(tenantId);
        List<String> allowed = "TENANT_OWNER".equals(callerRole)
            ? ASSIGNABLE_BY_OWNER : ASSIGNABLE_BY_ADMIN;
        if (!allowed.contains(role)) {
            auditService.logDenied("MEMBER_INVITE", "TenantInvitation", null,
                "Role " + role + " may not be assigned by " + callerRole);
            throw ApiException.forbidden("This role may not assign " + role);
        }
        if ("MERCHANT_VIEWER".equals(role) && (merchantIds == null || merchantIds.isEmpty())) {
            throw ApiException.badRequest("MERCHANT_VIEWER requires at least one merchant assignment");
        }
        if (merchantIds != null) {
            for (UUID merchantId : merchantIds) {
                merchantRepository.findByTenantIdAndId(tenantId, merchantId)
                    .orElseThrow(() -> ApiException.notFound("Merchant " + merchantId));
            }
        }
        TenantEntitlement ent = entitlementRepository.findByTenantId(tenantId).orElse(null);
        if (ent != null && ent.getMaxUsers() != null
                && membershipRepository.findByTenantId(tenantId).size() >= ent.getMaxUsers()) {
            throw ApiException.conflict("Tenant user limit reached (" + ent.getMaxUsers() + ")");
        }
        String rawToken = AuthService.randomToken();
        TenantInvitation invitation = new TenantInvitation();
        invitation.setTenantId(tenantId);
        invitation.setEmail(email.toLowerCase());
        invitation.setRole(role);
        invitation.setTokenHash(IdempotencyService.sha256Hex(rawToken));
        invitation.setExpiresAt(Instant.now().plus(INVITATION_TTL));
        invitation.setInvitedBy(TenantContextResolver.currentActorName());
        // Merchant scope is attached at acceptance (the membership does not
        // exist yet), so it is persisted on the invitation row (V5) rather
        // than held in memory: a restart must not lose the scope.
        if (merchantIds != null && !merchantIds.isEmpty()) {
            invitation.setMerchantScope(merchantIds.stream()
                .map(UUID::toString).collect(java.util.stream.Collectors.joining(",")));
        }
        invitation = invitationRepository.save(invitation);
        auditService.logRich("MEMBER_INVITED", "TenantInvitation", invitation.getId().toString(),
            "Invited " + email + " as " + role, tenantId, "SUCCESS", null, null);
        // The invitation is emailed via the configured provider (log
        // by default, SMTP when configured). Sending is best-effort —
        // a mail failure never fails the invite, and the response
        // still carries the accept link so the inviter can deliver it
        // by hand. (MailService already swallows provider failures;
        // this guard holds the contract even if a MailService
        // implementation throws.)
        sendInvitationEmailBestEffort(invitation.getEmail(), rawToken);
        return new InvitationCreated(toInvitationView(invitation),
            mailService.invitationAcceptLink(rawToken));
    }

    /** Best-effort invitation send shared by invite() and resend(). */
    private void sendInvitationEmailBestEffort(String email, String rawToken) {
        try {
            mailService.sendInvitationEmail(email, rawToken);
        } catch (RuntimeException e) {
            log.warn("MAIL_SEND_FAILED template=invitation to={} error={}",
                email, e.getClass().getSimpleName());
        }
    }

    @Transactional(readOnly = true)
    public List<InvitationView> listInvitations(UUID tenantId) {
        resolver.useTenant(tenantId);
        authz.requirePermission(tenantId, Permissions.MEMBERS_READ);
        return invitationRepository.findByTenantId(tenantId).stream()
            .map(this::toInvitationView).toList();
    }

    @Transactional
    public InvitationCreated resendInvitation(UUID tenantId, UUID invitationId) {
        resolver.useTenant(tenantId);
        authz.requireWrite(tenantId, Permissions.MEMBERS_INVITE);
        TenantInvitation invitation = invitationRepository.findById(invitationId)
            .filter(i -> i.getTenantId().equals(tenantId))
            .orElseThrow(() -> ApiException.notFound("Invitation"));
        if (!"PENDING".equals(invitation.getStatus())) {
            throw ApiException.conflict("Only a pending invitation can be resent");
        }
        String rawToken = AuthService.randomToken();
        invitation.setTokenHash(IdempotencyService.sha256Hex(rawToken));
        invitation.setExpiresAt(Instant.now().plus(INVITATION_TTL));
        invitation = invitationRepository.save(invitation);
        auditService.logRich("INVITATION_RESENT", "TenantInvitation", invitationId.toString(),
            "Invitation resent to " + invitation.getEmail(), tenantId, "SUCCESS", null, null);
        // Resend emails the new link (same best-effort rule as invite
        // — the old token is already replaced above, so the emailed
        // link is the only live one).
        sendInvitationEmailBestEffort(invitation.getEmail(), rawToken);
        return new InvitationCreated(toInvitationView(invitation),
            mailService.invitationAcceptLink(rawToken));
    }

    @Transactional
    public MemberView acceptInvitation(String rawToken, String password, String displayName) {
        String hash = IdempotencyService.sha256Hex(rawToken);
        TenantInvitation invitation = invitationRepository.findByTokenHash(hash)
            .orElseThrow(() -> ApiException.badRequest("Invalid or expired invitation"));
        if (!invitation.isUsable()) {
            throw ApiException.badRequest("Invalid or expired invitation");
        }
        AppUser user = userRepository.findByEmail(invitation.getEmail()).orElse(null);
        if (user == null) {
            user = new AppUser();
            user.setUsername(invitation.getEmail());
            user.setEmail(invitation.getEmail());
            user.setDisplayName(displayName);
            user.setPasswordHash(passwordEncoder.encode(password));
            user = userRepository.save(user);
        }
        if (membershipRepository.findByTenantIdAndUserId(invitation.getTenantId(), user.getId())
                .filter(TenantMembership::isActive).isPresent()) {
            throw ApiException.conflict("User is already a member of this tenant");
        }
        TenantMembership membership = new TenantMembership();
        membership.setTenantId(invitation.getTenantId());
        membership.setUserId(user.getId());
        membership.setRole(invitation.getRole());
        membership.setInvitedBy(invitation.getInvitedBy());
        membership = membershipRepository.save(membership);
        List<UUID> scope = invitation.getMerchantScope() == null
            || invitation.getMerchantScope().isBlank() ? List.of()
            : java.util.Arrays.stream(invitation.getMerchantScope().split(","))
                .map(UUID::fromString).toList();
        if (!scope.isEmpty()) {
            for (UUID merchantId : scope) {
                MerchantUserAccess access = new MerchantUserAccess();
                access.setTenantId(invitation.getTenantId());
                access.setMembershipId(membership.getId());
                access.setMerchantId(merchantId);
                accessRepository.save(access);
            }
        }
        invitation.setStatus("ACCEPTED");
        invitation.setAcceptedAt(Instant.now());
        invitationRepository.save(invitation);
        auditService.logRich("INVITATION_ACCEPTED", "TenantInvitation",
            invitation.getId().toString(),
            invitation.getEmail() + " joined as " + invitation.getRole(),
            invitation.getTenantId(), "SUCCESS", null, null);
        return new MemberView(membership.getId(), user.getId(), user.getUsername(),
            user.getEmail(), user.getDisplayName(), membership.getRole(),
            membership.getStatus(), scope, membership.getCreatedAt());
    }

    @Transactional
    public MemberView updateMember(UUID tenantId, UUID membershipId, String role, String status) {
        resolver.useTenant(tenantId);
        TenantMembership membership = membershipOrThrow(tenantId, membershipId);
        String callerRole = authz.currentRole(tenantId);
        if (role != null && !role.equals(membership.getRole())) {
            authz.requireWrite(tenantId, Permissions.MEMBERS_UPDATE_ROLE);
            List<String> allowed = "TENANT_OWNER".equals(callerRole)
                ? ASSIGNABLE_BY_OWNER : ASSIGNABLE_BY_ADMIN;
            if (!allowed.contains(role)) {
                auditService.logDenied("MEMBER_ROLE_CHANGED", "TenantMembership",
                    membershipId.toString(), "Role " + role + " may not be assigned by " + callerRole);
                throw ApiException.forbidden("This role may not assign " + role);
            }
            membership.setRole(role);
            auditService.logRich("MEMBER_ROLE_CHANGED", "TenantMembership",
                membershipId.toString(), "Role -> " + role, tenantId, "SUCCESS", null, null);
        }
        if (status != null && !status.equals(membership.getStatus())) {
            authz.requireWrite(tenantId, Permissions.MEMBERS_DISABLE);
            if ("TENANT_OWNER".equals(membership.getRole()) && "ACTIVE".equals(membership.getStatus())
                    && membershipRepository.countByTenantIdAndRoleAndStatus(
                        tenantId, "TENANT_OWNER", "ACTIVE") <= 1) {
                throw ApiException.conflict("Cannot disable the last active tenant owner");
            }
            membership.setStatus(status);
            auditService.logRich("MEMBER_STATUS_CHANGED", "TenantMembership",
                membershipId.toString(), "Status -> " + status, tenantId, "SUCCESS", null, null);
            if (!"ACTIVE".equals(status)) {
                authService.revokeAllSessions(membership.getUserId());
            }
        }
        membership = membershipRepository.save(membership);
        AppUser user = userRepository.findById(membership.getUserId()).orElse(null);
        List<UUID> merchants = accessRepository
            .findByTenantIdAndMembershipId(tenantId, membership.getId())
            .stream().map(MerchantUserAccess::getMerchantId).toList();
        return new MemberView(membership.getId(), membership.getUserId(),
            user == null ? null : user.getUsername(),
            user == null ? null : user.getEmail(),
            user == null ? null : user.getDisplayName(),
            membership.getRole(), membership.getStatus(), merchants, membership.getCreatedAt());
    }

    @Transactional
    public void revokeMember(UUID tenantId, UUID membershipId) {
        updateMember(tenantId, membershipId, null, "REVOKED");
    }

    // ------------------------------------------------------- merchant access
    @Transactional
    public void assignMerchantUser(UUID tenantId, UUID merchantId, UUID membershipId) {
        resolver.useTenant(tenantId);
        authz.requireWrite(tenantId, Permissions.MERCHANTS_ASSIGN);
        TenantMembership membership = membershipOrThrow(tenantId, membershipId);
        merchantRepository.findByTenantIdAndId(tenantId, merchantId)
            .orElseThrow(() -> ApiException.notFound("Merchant " + merchantId));
        if (accessRepository.findByMembershipIdAndMerchantId(membershipId, merchantId).isPresent()) {
            return;
        }
        MerchantUserAccess access = new MerchantUserAccess();
        access.setTenantId(tenantId);
        access.setMembershipId(membershipId);
        access.setMerchantId(merchantId);
        accessRepository.save(access);
        auditService.logRich("MERCHANT_ACCESS_GRANTED", "MerchantUserAccess",
            membershipId.toString(),
            "Merchant access granted to membership " + membershipId,
            tenantId, "SUCCESS", null, null);
    }

    @Transactional
    public void revokeMerchantUser(UUID tenantId, UUID merchantId, UUID membershipId) {
        resolver.useTenant(tenantId);
        authz.requireWrite(tenantId, Permissions.MERCHANTS_ASSIGN);
        membershipOrThrow(tenantId, membershipId);
        accessRepository.deleteByMembershipIdAndMerchantId(membershipId, merchantId);
        auditService.logRich("MERCHANT_ACCESS_REVOKED", "MerchantUserAccess",
            membershipId.toString(),
            "Merchant access revoked for membership " + membershipId,
            tenantId, "SUCCESS", null, null);
    }

    // ------------------------------------------------------- API credentials
    @Transactional
    public ApiCredentialCreated createApiCredential(UUID tenantId, UUID merchantId,
                                                    String name, String scopes) {
        resolver.useTenant(tenantId);
        authz.requireWrite(tenantId, Permissions.API_CREDENTIALS_MANAGE);
        merchantRepository.findByTenantIdAndId(tenantId, merchantId)
            .orElseThrow(() -> ApiException.notFound("Merchant " + merchantId));
        String publicId = "ak_" + randomPublicId();
        String secret = "sk_live_" + AuthService.randomToken() + AuthService.randomToken();
        ApiCredential cred = new ApiCredential();
        cred.setTenantId(tenantId);
        cred.setMerchantId(merchantId);
        cred.setPublicId(publicId);
        cred.setName(name);
        cred.setSecretHash(IdempotencyService.sha256Hex(secret));
        cred.setScopes(scopes == null || scopes.isBlank() ? "payments.read" : scopes);
        cred = credentialRepository.save(cred);
        auditService.logRich("API_CREDENTIAL_CREATED", "ApiCredential", cred.getId().toString(),
            "API credential " + name + " created for merchant " + merchantId,
            tenantId, "SUCCESS", null, null);
        return new ApiCredentialCreated(toCredentialView(cred), secret);
    }

    @Transactional(readOnly = true)
    public List<ApiCredentialView> listApiCredentials(UUID tenantId) {
        resolver.useTenant(tenantId);
        authz.requirePermission(tenantId, Permissions.API_CREDENTIALS_MANAGE);
        return credentialRepository.findByTenantId(tenantId).stream()
            .map(this::toCredentialView).toList();
    }

    @Transactional
    public void revokeApiCredential(UUID tenantId, UUID credentialId) {
        resolver.useTenant(tenantId);
        authz.requireWrite(tenantId, Permissions.API_CREDENTIALS_MANAGE);
        ApiCredential cred = credentialRepository.findById(credentialId)
            .filter(c -> c.getTenantId().equals(tenantId))
            .orElseThrow(() -> ApiException.notFound("API credential"));
        cred.setStatus("REVOKED");
        credentialRepository.save(cred);
        auditService.logRich("API_CREDENTIAL_REVOKED", "ApiCredential",
            credentialId.toString(), "API credential revoked", tenantId, "SUCCESS", null, null);
    }

    // ------------------------------------------------------------- plan
    @Transactional(readOnly = true)
    public PlanView plan(UUID tenantId) {
        resolver.useTenant(tenantId);
        authz.requirePermission(tenantId, Permissions.PLAN_READ);
        TenantEntitlement ent = entitlementRepository.findByTenantId(tenantId)
            .orElseGet(() -> {
                TenantEntitlement e = new TenantEntitlement();
                e.setTenantId(tenantId);
                return e;
            });
        return new PlanView(ent.getPlanCode(), ent.getMaxMerchants(), ent.getMaxUsers(),
            ent.getMaxImportRows(), ent.getMonthlyTransactionLimit(),
            merchantRepository.countByTenantId(tenantId),
            membershipRepository.findByTenantId(tenantId).size());
    }

    // -------------------------------------------------------------- helpers
    private Tenant tenantOrThrow(UUID tenantId) {
        return tenantRepository.findById(tenantId)
            .orElseThrow(() -> ApiException.notFound("Tenant"));
    }

    private TenantMembership membershipOrThrow(UUID tenantId, UUID membershipId) {
        return membershipRepository.findById(membershipId)
            .filter(m -> m.getTenantId().equals(tenantId))
            .orElseThrow(() -> ApiException.notFound("Membership"));
    }

    private TenantResponse toResponse(Tenant t) {
        return new TenantResponse(t.getId(), t.getSlug(), t.getName(), t.getStatus(),
            t.getTimezone(), t.getContactEmail(), t.getRefundApprovalThresholdPaise(),
            t.getCreatedAt());
    }

    private InvitationView toInvitationView(TenantInvitation i) {
        return new InvitationView(i.getId(), i.getEmail(), i.getRole(), i.getStatus(),
            i.getExpiresAt(), i.getCreatedAt());
    }

    private ApiCredentialView toCredentialView(ApiCredential c) {
        return new ApiCredentialView(c.getId(), c.getPublicId(), c.getName(), c.getScopes(),
            c.getStatus(), c.getLastUsedAt(), c.getCreatedAt());
    }

    private static String randomPublicId() {
        byte[] bytes = new byte[12];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
