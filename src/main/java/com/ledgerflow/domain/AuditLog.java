package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.util.UUID;

/** Append-only audit trail. Rows are never updated or deleted by the app. */
@Entity
@Table(name = "audit_logs")
@Getter @Setter @NoArgsConstructor
public class AuditLog extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(nullable = false, length = 128)
    private String actor;

    @Column(nullable = false, length = 128)
    private String action;

    @Column(name = "entity_type", nullable = false, length = 128)
    private String entityType;

    @Column(name = "entity_id", length = 128)
    private String entityId;

    @Column(length = 2000)
    private String details;

    /** Actor's user id, when the actor is a known user (SAAS §12). */
    @Column(name = "actor_user_id", columnDefinition = "uuid")
    private UUID actorUserId;

    /** USER / PLATFORM_USER / API / SYSTEM. */
    @Column(name = "actor_type", length = 32)
    private String actorType;

    /** SUCCESS / DENIED / FAILED. */
    @Column(length = 32)
    private String outcome;

    @Column(name = "reason_code", length = 128)
    private String reasonCode;

    @Column(name = "request_id", length = 64)
    private String requestId;

    /** Sanitised JSON metadata. Never contains secrets (no password hashes,
     *  session ids, invitation tokens, API secrets or auth headers). */
    @Column(columnDefinition = "TEXT")
    private String metadata;
}
