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
 * Controlled manual financial adjustment (SAAS §5.5). Proposed by an
 * Operations Manager or authorised Operations Operator, approved by a
 * DIFFERENT Operations Manager, then posted as a new balanced journal
 * entry (the original entries are never edited). Statuses: PENDING /
 * APPROVED / REJECTED / POSTED. If no threshold is configured, every
 * manual adjustment requires approval.
 */
@Entity
@Table(name = "financial_adjustments")
@Getter @Setter @NoArgsConstructor
public class FinancialAdjustment extends BaseEntity {

    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(name = "merchant_id", nullable = false, columnDefinition = "uuid")
    private UUID merchantId;

    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    /** CREDIT_MERCHANT (increase merchant payable) / DEBIT_MERCHANT (decrease). */
    @Column(nullable = false, length = 32)
    private String direction;

    @Column(nullable = false, length = 1000)
    private String reason;

    @Column(name = "proposed_by", nullable = false, columnDefinition = "uuid")
    private UUID proposedBy;

    @Column(name = "proposed_by_email", length = 200)
    private String proposedByEmail;

    @Column(nullable = false, length = 32)
    private String status = "PENDING";

    @Column(name = "approver_id", columnDefinition = "uuid")
    private UUID approverId;

    @Column(name = "decided_at")
    private Instant decidedAt;

    @Column(name = "journal_entry_id", columnDefinition = "uuid")
    private UUID journalEntryId;
}
