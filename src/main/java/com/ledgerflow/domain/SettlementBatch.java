package com.ledgerflow.domain;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** An immutable settlement batch: one merchant, one period, one payout. */
@Entity
@Table(name = "settlement_batches",
       uniqueConstraints = {
           @UniqueConstraint(
               name = "uq_settlement_tenant_merchant_period",
               columnNames = {"tenant_id", "merchant_id", "period_start", "period_end"}),
           @UniqueConstraint(
               name = "uq_settlement_tenant_batch_ref",
               columnNames = {"tenant_id", "batch_ref"})})
@Getter @Setter @NoArgsConstructor
public class SettlementBatch extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(name = "batch_ref", nullable = false, length = 64)
    private String batchRef;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "merchant_id")
    private Merchant merchant;

    @Column(name = "period_start", nullable = false)
    private LocalDate periodStart;

    @Column(name = "period_end", nullable = false)
    private LocalDate periodEnd;

    /** Cutoff: only payments captured at or before this instant are eligible. */
    @Column(name = "cutoff_at", nullable = false)
    private Instant cutoffAt;

    /**
     * Timezone the period was interpreted in (reliability §7).
     * New batches: "Asia/Kolkata". Pre-V6 batches are backfilled "UTC"
     * with the legacy policy below: they were cut off at period-end
     * 23:59:59 UTC, and that history is not rewritten as Kolkata.
     */
    @Column(name = "cutoff_timezone", nullable = false, length = 64)
    private String cutoffTimezone = SettlementCutoff.ZONE.getId();

    /**
     * Cutoff policy: PERIOD_END_23_59_59_ASIA_KOLKATA (default),
     * EXPLICIT_INSTANT (an explicit cutoffAt was supplied),
     * LEGACY_UTC_PERIOD_END (pre-V6 batches).
     */
    @Column(name = "cutoff_policy", nullable = false, length = 64)
    private String cutoffPolicy = SettlementCutoff.POLICY_KOLKATA;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private SettlementStatus status = SettlementStatus.PENDING;

    @Column(name = "gross_amount_paise", nullable = false)
    private long grossAmountPaise = 0;

    @Column(name = "fee_amount_paise", nullable = false)
    private long feeAmountPaise = 0;

    @Column(name = "refund_amount_paise", nullable = false)
    private long refundAmountPaise = 0;

    /** Net amount payable to the merchant for this batch. */
    @Column(name = "net_payable_paise", nullable = false)
    private long netPayablePaise = 0;

    @Column(name = "item_count", nullable = false)
    private int itemCount = 0;

    @OneToMany(mappedBy = "batch", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<SettlementItem> items = new ArrayList<>();
}
