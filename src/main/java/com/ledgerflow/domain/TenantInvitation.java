package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * Pending invitation to join a tenant (SAAS §7.2). Only the SHA-256 hash
 * of the token is stored; the raw token is single-use and expires.
 */
@Entity
@Table(name = "tenant_invitations")
@Getter @Setter @NoArgsConstructor
public class TenantInvitation extends BaseEntity {

    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(nullable = false, length = 200)
    private String email;

    @Column(nullable = false, length = 64)
    private String role;

    /** SHA-256 hex of the invitation token. The raw token is never stored. */
    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;

    /** PENDING / ACCEPTED / EXPIRED / REVOKED. */
    @Column(nullable = false, length = 32)
    private String status = "PENDING";

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "accepted_at")
    private Instant acceptedAt;

    @Column(name = "invited_by", length = 200)
    private String invitedBy;

    /** Comma-separated merchant UUIDs for a MERCHANT_VIEWER invitation
     *  (V5). Read back at acceptance; empty for other roles. */
    @Column(name = "merchant_scope", columnDefinition = "TEXT")
    private String merchantScope;

    public boolean isUsable() {
        return "PENDING".equals(status) && expiresAt.isAfter(Instant.now());
    }
}
