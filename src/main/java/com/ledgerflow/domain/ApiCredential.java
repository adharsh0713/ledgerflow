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
 * Merchant-scoped API credential (SAAS §3.4). Tied to one tenant and one
 * merchant, revocable, narrow scopes. Never a human password, never a
 * human session. Only the SHA-256 hash of the secret is stored; the
 * secret itself is shown exactly once, at creation.
 */
@Entity
@Table(name = "api_credentials")
@Getter @Setter @NoArgsConstructor
public class ApiCredential extends BaseEntity {

    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(name = "merchant_id", nullable = false, columnDefinition = "uuid")
    private UUID merchantId;

    /** Public id, used as the HTTP Basic username (e.g. ak_...). */
    @Column(name = "public_id", nullable = false, unique = true, length = 64)
    private String publicId;

    @Column(nullable = false, length = 200)
    private String name;

    /** SHA-256 hex of the secret. The raw secret is never stored. */
    @Column(name = "secret_hash", nullable = false, length = 64)
    private String secretHash;

    /** Comma-separated permission codes, e.g. "payments.read,payments.capture". */
    @Column(nullable = false, length = 500)
    private String scopes = "payments.read";

    /** ACTIVE / REVOKED. */
    @Column(nullable = false, length = 32)
    private String status = "ACTIVE";

    @Column(name = "last_used_at")
    private Instant lastUsedAt;
}
