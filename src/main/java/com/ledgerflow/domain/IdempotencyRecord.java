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
 * Stored result of a write operation, keyed by the client's Idempotency-Key.
 * Unique on (tenant, key, merchant, operation): the DB, not just application code,
 * guarantees a retry cannot double-post. Same key + same body -> stored
 * response is returned. Same key + different body -> 409 Conflict.
 */
@Entity
@Table(name = "idempotency_records",
       uniqueConstraints = @UniqueConstraint(
           name = "uq_idempotency_tenant_key_scope",
           columnNames = {"tenant_id", "idempotency_key", "merchant_id", "operation"}))
@Getter @Setter @NoArgsConstructor
public class IdempotencyRecord extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(name = "idempotency_key", nullable = false, length = 128)
    private String idempotencyKey;

    /** Scope: merchant id, or payment id for payment-scoped operations. */
    @Column(name = "merchant_id", length = 128)
    private String merchantId;

    @Column(nullable = false, length = 64)
    private String operation;

    /** SHA-256 of the canonical request body. */
    @Column(name = "request_hash", nullable = false, length = 64)
    private String requestHash;

    /**
     * Hash function version: 1 = the pre-Phase-2 ad-hoc string concat
     * (currency omitted for create, sentinel -1 for null amounts),
     * 2 = canonical JSON of all business-significant fields. A replay
     * compares with the function the stored row was written under, so a
     * hash-function change can never false-409 an old key.
     */
    @Column(name = "hash_version", nullable = false)
    private int hashVersion = 2;

    /**
     * Lifecycle: IN_PROGRESS while the claimed operation is executing
     * (the row is reserved in its own short transaction before the
     * business transaction starts, so a concurrent duplicate sees it),
     * COMPLETED once the result is stored in the same transaction as
     * the business effect. A crashed claim stays IN_PROGRESS until the
     * lease expires (see IdempotencyService.CLAIM_LEASE) and a retry
     * reclaims it; a rolled-back transaction releases its claim
     * immediately via an after-completion hook.
     */
    @Column(nullable = false, length = 32)
    private String status = "COMPLETED";

    /** Serialised response body returned to the client. */
    @Column(name = "response_body", nullable = false, columnDefinition = "TEXT")
    private String responseBody;

    @Column(name = "http_status", nullable = false)
    private int httpStatus;
}
