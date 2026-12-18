package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * User-to-tenant relationship (SAAS §7.3). Exactly one active tenant role
 * per membership in v1; a user may hold different roles in different tenants.
 */
@Entity
@Table(name = "tenant_memberships",
       uniqueConstraints = @UniqueConstraint(
           name = "uq_membership_tenant_user",
           columnNames = {"tenant_id", "user_id"}))
@Getter @Setter @NoArgsConstructor
public class TenantMembership extends BaseEntity {

    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(name = "user_id", nullable = false, columnDefinition = "uuid")
    private UUID userId;

    /** TENANT_OWNER / TENANT_ADMIN / OPERATIONS_MANAGER /
     *  OPERATIONS_OPERATOR / RECONCILIATION_OPERATOR / AUDITOR /
     *  MERCHANT_VIEWER (SAAS §4.2). */
    @Column(nullable = false, length = 64)
    private String role;

    /** ACTIVE / DISABLED / REVOKED. */
    @Column(nullable = false, length = 32)
    private String status = "ACTIVE";

    @Column(name = "invited_by", length = 200)
    private String invitedBy;

    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    public boolean isActive() {
        return "ACTIVE".equals(status);
    }
}
