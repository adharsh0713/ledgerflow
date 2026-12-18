package com.ledgerflow.security;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Authenticated principal for both human users (cookie session or HTTP
 * Basic) and merchant-scoped API credentials (SAAS §3.4).
 *
 * <p>Human users carry their platform roles and tenant memberships; the
 * effective tenant role is resolved per request by
 * {@link AuthorizationService} from the membership in the selected tenant,
 * never from a global role. Legacy Spring authorities (ROLE_OPERATOR etc.)
 * are derived from the membership role ONLY as a coarse controller gate;
 * the service layer always checks permission codes.
 */
public class LedgerFlowPrincipal implements UserDetails {

    public record MembershipView(UUID tenantId, String tenantSlug, String tenantName,
                                 String role, String status) {}

    public enum Kind { USER, API_CREDENTIAL }

    private final Kind kind;
    private final UUID userId;
    private final String username;
    private final String email;
    private final String displayName;
    private final String passwordHash;
    private final boolean enabled;
    private final List<String> platformRoles;
    private final List<MembershipView> memberships;
    // API-credential fields (kind == API_CREDENTIAL only).
    private final UUID credentialTenantId;
    private final UUID credentialMerchantId;
    private final List<String> credentialScopes;
    private final String credentialPublicId;

    private LedgerFlowPrincipal(Kind kind, UUID userId, String username, String email,
                                String displayName, String passwordHash, boolean enabled,
                                List<String> platformRoles, List<MembershipView> memberships,
                                UUID credentialTenantId, UUID credentialMerchantId,
                                List<String> credentialScopes, String credentialPublicId) {
        this.kind = kind;
        this.userId = userId;
        this.username = username;
        this.email = email;
        this.displayName = displayName;
        this.passwordHash = passwordHash;
        this.enabled = enabled;
        this.platformRoles = platformRoles == null ? List.of() : List.copyOf(platformRoles);
        this.memberships = memberships == null ? List.of() : List.copyOf(memberships);
        this.credentialTenantId = credentialTenantId;
        this.credentialMerchantId = credentialMerchantId;
        this.credentialScopes = credentialScopes == null ? List.of() : List.copyOf(credentialScopes);
        this.credentialPublicId = credentialPublicId;
    }

    public static LedgerFlowPrincipal forUser(UUID userId, String username, String email,
                                              String displayName, String passwordHash,
                                              boolean enabled, List<String> platformRoles,
                                              List<MembershipView> memberships) {
        return new LedgerFlowPrincipal(Kind.USER, userId, username, email, displayName,
            passwordHash, enabled, platformRoles, memberships, null, null, null, null);
    }

    public static LedgerFlowPrincipal forApiCredential(UUID tenantId, UUID merchantId,
                                                       List<String> scopes, String publicId) {
        return new LedgerFlowPrincipal(Kind.API_CREDENTIAL, null, publicId, null, null,
            null, true, List.of(), List.of(), tenantId, merchantId, scopes, publicId);
    }

    public Kind getKind() { return kind; }
    public UUID getUserId() { return userId; }
    public String getEmail() { return email; }
    public String getDisplayName() { return displayName; }
    public List<String> getPlatformRoles() { return platformRoles; }
    public List<MembershipView> getMemberships() { return memberships; }
    public UUID getCredentialTenantId() { return credentialTenantId; }
    public UUID getCredentialMerchantId() { return credentialMerchantId; }
    public List<String> getCredentialScopes() { return credentialScopes; }
    public String getCredentialPublicId() { return credentialPublicId; }

    public boolean isApiCredential() { return kind == Kind.API_CREDENTIAL; }

    public MembershipView membershipIn(UUID tenantId) {
        if (tenantId == null) return null;
        return memberships.stream()
            .filter(m -> tenantId.equals(m.tenantId()) && "ACTIVE".equals(m.status()))
            .findFirst().orElse(null);
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        List<GrantedAuthority> out = new ArrayList<>();
        for (String r : platformRoles) out.add(new SimpleGrantedAuthority("ROLE_" + r));
        if (kind == Kind.API_CREDENTIAL) {
            out.add(new SimpleGrantedAuthority("ROLE_API_CREDENTIAL"));
            return out;
        }
        // Legacy coarse roles, derived from the membership roles the user holds.
        // The service layer re-checks permission codes per tenant; this only
        // gates the pre-existing @PreAuthorize annotations.
        for (MembershipView m : memberships) {
            if (!"ACTIVE".equals(m.status())) continue;
            switch (m.role()) {
                case "TENANT_OWNER", "TENANT_ADMIN", "OPERATIONS_MANAGER",
                     "OPERATIONS_OPERATOR", "RECONCILIATION_OPERATOR" ->
                    out.add(new SimpleGrantedAuthority("ROLE_OPERATOR"));
                case "AUDITOR" -> out.add(new SimpleGrantedAuthority("ROLE_AUDITOR"));
                case "MERCHANT_VIEWER" ->
                    out.add(new SimpleGrantedAuthority("ROLE_MERCHANT_VIEWER"));
                default -> { }
            }
        }
        return out.stream().distinct().toList();
    }

    @Override public String getPassword() { return passwordHash; }
    @Override public String getUsername() { return username; }
    @Override public boolean isAccountNonExpired() { return true; }
    @Override public boolean isAccountNonLocked() { return true; }
    @Override public boolean isCredentialsNonExpired() { return true; }
    @Override public boolean isEnabled() { return enabled; }
}
