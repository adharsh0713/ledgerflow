package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.util.UUID;

/** One payment inside a settlement batch, with its settled amounts. */
@Entity
@Table(name = "settlement_items")
@Getter @Setter @NoArgsConstructor
public class SettlementItem extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "settlement_batch_id")
    private SettlementBatch batch;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "payment_id")
    private Payment payment;

    @Column(name = "gross_amount_paise", nullable = false)
    private long grossAmountPaise;

    @Column(name = "fee_amount_paise", nullable = false)
    private long feeAmountPaise;

    @Column(name = "refund_amount_paise", nullable = false)
    private long refundAmountPaise;

    @Column(name = "net_payable_paise", nullable = false)
    private long netPayablePaise;
}
