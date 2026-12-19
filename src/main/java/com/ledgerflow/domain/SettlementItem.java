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

/** One payment inside a settlement batch, with its settled amounts.
 *  Uniqueness is a database fact (V6): one row per (tenant, payment)
 *  and one row per (tenant, batch, payment), so no payment can be
 *  allocated to two batches even by two concurrent settlements. */
@Entity
@Table(name = "settlement_items",
       uniqueConstraints = {
           @UniqueConstraint(
               name = "uq_settlement_item_tenant_payment",
               columnNames = {"tenant_id", "payment_id"}),
           @UniqueConstraint(
               name = "uq_settlement_item_tenant_batch_payment",
               columnNames = {"tenant_id", "settlement_batch_id", "payment_id"})})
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
