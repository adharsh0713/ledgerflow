package com.ledgerflow.security;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.PlatformUserRoleRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * DB-backed users (SaaS-3): replaces the hard-coded in-memory demo users.
 * Login accepts the username or the email. A disabled or locked user
 * cannot authenticate. The principal carries platform roles and tenant
 * memberships; per-tenant authorization happens in AuthorizationService.
 */
@Service
public class AppUserDetailsService implements UserDetailsService {

    private final AppUserRepository userRepository;
    private final TenantMembershipRepository membershipRepository;
    private final PlatformUserRoleRepository platformRoleRepository;
    private final TenantRepository tenantRepository;

    public AppUserDetailsService(AppUserRepository userRepository,
                                 TenantMembershipRepository membershipRepository,
                                 PlatformUserRoleRepository platformRoleRepository,
                                 TenantRepository tenantRepository) {
        this.userRepository = userRepository;
        this.membershipRepository = membershipRepository;
        this.platformRoleRepository = platformRoleRepository;
        this.tenantRepository = tenantRepository;
    }

    @Override
    public UserDetails loadUserByUsername(String usernameOrEmail) throws UsernameNotFoundException {
        AppUser user = userRepository.findByUsernameOrEmail(usernameOrEmail, usernameOrEmail)
            .orElseThrow(() -> new UsernameNotFoundException("User not found"));
        return toPrincipal(user);
    }

    /** Principal for a known user id (cookie-session authentication). */
    public UserDetails loadUserById(java.util.UUID userId) throws UsernameNotFoundException {
        AppUser user = userRepository.findById(userId)
            .orElseThrow(() -> new UsernameNotFoundException("User not found"));
        return toPrincipal(user);
    }

    private UserDetails toPrincipal(AppUser user) {
        boolean enabled = "ACTIVE".equals(user.getStatus()) && !user.isLocked();
        List<String> platformRoles = platformRoleRepository.findByUserId(user.getId())
            .stream().map(r -> r.getRole()).toList();
        List<LedgerFlowPrincipal.MembershipView> memberships =
            membershipRepository.findByUserId(user.getId()).stream()
                .map(this::toView).toList();
        return LedgerFlowPrincipal.forUser(user.getId(), user.getUsername(), user.getEmail(),
            user.getDisplayName(), user.getPasswordHash(), enabled, platformRoles, memberships);
    }

    private LedgerFlowPrincipal.MembershipView toView(TenantMembership m) {
        String slug = tenantRepository.findById(m.getTenantId())
            .map(t -> t.getSlug()).orElse("");
        String name = tenantRepository.findById(m.getTenantId())
            .map(t -> t.getName()).orElse("");
        return new LedgerFlowPrincipal.MembershipView(
            m.getTenantId(), slug, name, m.getRole(), m.getStatus());
    }
}
