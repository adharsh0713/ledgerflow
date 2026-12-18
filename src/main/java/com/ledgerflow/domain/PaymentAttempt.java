package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.util.UUID;

/** One processor attempt (authorisation / capture / refund / void).
 *  Failed attempts are recorded, never hidden - a failed authorisation
 *  is not a successful payment. */
@Entity
@Table(name = "payment_attempts")
@Getter @Setter @NoArgsConstructor
public class PaymentAttempt extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "payment_id")
    private Payment payment;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private AttemptType type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private AttemptStatus status;

    @Column(name = "amount_paise")
    private Long amountPaise;

    @Column(length = 500)
    private String reason;
}
