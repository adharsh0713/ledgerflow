package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.UUID;

/**
 * One simulated payout attempt for a settlement batch (roadmap M4).
 *
 * <p>There is no real bank payout in v1 (see docs/LIMITATIONS.md): the
 * attempt is simulated, mirroring the existing {@code simulateFailure}
 * pattern. The lifecycle exists for real: every attempt is preserved,
 * a failed attempt can be retried with a new attempt number, and the
 * payout ledger posting is made exactly once, on the single SUCCEEDED
 * attempt (enforced by a partial unique index in V6 as well as by the
 * service check). When a payout is abandoned after failed attempts the
 * batch moves to SettlementStatus.FAILED, which is terminal: no further
 * attempts are accepted for that batch.
 */
@Entity
@Table(name = "payout_attempts",
       uniqueConstraints = @UniqueConstraint(
           name = "uq_payout_tenant_batch_attempt",
           columnNames = {"tenant_id", "settlement_batch_id", "attempt_number"}))
@Getter @Setter @NoArgsConstructor
public class PayoutAttempt extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "settlement_batch_id")
    private SettlementBatch settlementBatch;

    /** 1-based attempt number for this batch; never reused. */
    @Column(name = "attempt_number", nullable = false)
    private int attemptNumber;

    /** PENDING while the attempt is being recorded, then SUCCEEDED or FAILED. */
    @Column(nullable = false, length = 32)
    private String status = "PENDING";

    /** Amount the payout attempted to move, paise (the batch net payable). */
    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    /** Why the attempt failed (simulated failure or error); null on success. */
    @Column(name = "failure_reason", length = 500)
    private String failureReason;
}
