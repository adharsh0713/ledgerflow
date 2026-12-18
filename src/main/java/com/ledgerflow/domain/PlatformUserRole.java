package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.UUID;

/**
 * Platform staff roles (SAAS §4.1). Deliberately separate from tenant
 * roles: a platform role is never stored on a tenant membership, and a
 * platform role grants no access to tenant financial records.
 */
@Entity
@Table(name = "platform_user_roles",
       uniqueConstraints = @UniqueConstraint(
           name = "uq_platform_role",
           columnNames = {"user_id", "role"}))
@Getter @Setter @NoArgsConstructor
public class PlatformUserRole extends BaseEntity {

    @Column(name = "user_id", nullable = false, columnDefinition = "uuid")
    private UUID userId;

    /** PLATFORM_ADMIN / PLATFORM_SUPPORT. */
    @Column(nullable = false, length = 64)
    private String role;
}
