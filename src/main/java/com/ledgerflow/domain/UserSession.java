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
 * Server-side browser session (SAAS §8). The raw token is held only in an
 * HttpOnly SameSite cookie on the client; only its SHA-256 hash is stored.
 * Logout, disablement and password reset revoke sessions (SAAS §16.1).
 */
@Entity
@Table(name = "user_sessions")
@Getter @Setter @NoArgsConstructor
public class UserSession extends BaseEntity {

    @Column(name = "user_id", nullable = false, columnDefinition = "uuid")
    private UUID userId;

    /** SHA-256 hex of the session token. The raw token is never stored. */
    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;

    /** SHA-256 hex of the CSRF token bound to this session (nullable for
     *  sessions created before CSRF binding, e.g. API sessions). */
    @Column(name = "csrf_token_hash", length = 64)
    private String csrfTokenHash;

    /** Workspace currently selected in this session, if any. */
    @Column(name = "current_tenant_id", columnDefinition = "uuid")
    private UUID currentTenantId;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "last_seen_at", nullable = false)
    private Instant lastSeenAt;

    @Column(nullable = false)
    private boolean revoked = false;

    @Column(name = "user_agent", length = 500)
    private String userAgent;

    @Column(name = "ip_address", length = 64)
    private String ipAddress;

    public boolean isUsable() {
        return !revoked && expiresAt.isAfter(Instant.now());
    }
}
