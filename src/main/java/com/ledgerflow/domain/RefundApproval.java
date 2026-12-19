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
 * Maker-checker record for a high-value refund (SAAS §5.5). A refund above
 * the tenant's approval threshold is never executed by its requester: it
 * waits here until a DIFFERENT Operations Manager approves it, then the
 * approval executes the refund. Statuses: PENDING / APPROVED / REJECTED /
 * EXECUTED.
 */
@Entity
@Table(name = "refund_approvals")
@Getter @Setter @NoArgsConstructor
public class RefundApproval extends BaseEntity {

    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(name = "payment_id", nullable = false, columnDefinition = "uuid")
    private UUID paymentId;

    @Column(name = "merchant_id", nullable = false, columnDefinition = "uuid")
    private UUID merchantId;

    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    @Column(name = "requested_by", nullable = false, columnDefinition = "uuid")
    private UUID requestedBy;

    @Column(name = "requested_by_email", length = 200)
    private String requestedByEmail;

    /**
     * The client's Idempotency-Key for the refund request, if one was
     * sent (Phase 2). When the approval executes the refund, the result
     * is stored against this key, so a later retry of the original
     * request replays the executed refund instead of failing.
     */
    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(nullable = false, length = 32)
    private String status = "PENDING";

    @Column(name = "approver_id", columnDefinition = "uuid")
    private UUID approverId;

    @Column(name = "decided_at")
    private Instant decidedAt;

    @Column(length = 1000)
    private String reason;
}
