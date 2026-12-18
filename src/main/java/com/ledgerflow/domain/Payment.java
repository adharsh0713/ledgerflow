package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * A simulated payment. All money is integer paise (long), currency INR.
 * {@code @Version} gives optimistic locking; capture/refund also take a
 * pessimistic write lock on the row so two concurrent captures cannot both post.
 */
@Entity
@Table(name = "payments",
       uniqueConstraints = @UniqueConstraint(
           name = "uq_payment_tenant_merchant_reference",
           columnNames = {"tenant_id", "merchant_id", "merchant_reference"}))
@Getter @Setter @NoArgsConstructor
public class Payment extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "merchant_id")
    private Merchant merchant;

    /** Merchant-supplied reference, e.g. "PAY-001". Unique per merchant.
     *  This is the key the reconciliation engine matches statement rows on. */
    @Column(name = "merchant_reference", nullable = false, length = 128)
    private String merchantReference;

    /** Authorised amount, paise. */
    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    @Column(nullable = false, length = 3)
    private String currency = Money.CURRENCY;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private PaymentStatus status = PaymentStatus.CREATED;

    /** Amount actually captured, paise (0 until capture). */
    @Column(name = "captured_paise", nullable = false)
    private long capturedPaise = 0;

    /** Amount refunded so far, paise. */
    @Column(name = "refunded_paise", nullable = false)
    private long refundedPaise = 0;

    /** Fee charged on the capture, paise (2% of captured). */
    @Column(name = "fee_paise", nullable = false)
    private long feePaise = 0;

    @Column(name = "authorized_at")
    private Instant authorizedAt;

    @Column(name = "captured_at")
    private Instant capturedAt;

    /** Settlement batch that paid this payment out, null until settled. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "settlement_batch_id")
    private SettlementBatch settlementBatch;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    /** Remaining refundable amount. */
    public long refundablePaise() {
        return capturedPaise - refundedPaise;
    }

    /** Net amount currently owed to the merchant for this payment. */
    public long netPayablePaise() {
        return capturedPaise - feePaise - (refundedPaise - Money.feeRefundFor(refundedPaise));
    }
}
