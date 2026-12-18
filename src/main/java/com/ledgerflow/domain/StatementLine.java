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

import java.time.LocalDate;
import java.util.UUID;

/** One row of an imported statement, preserved exactly as imported. */
@Entity
@Table(name = "statement_lines")
@Getter @Setter @NoArgsConstructor
public class StatementLine extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "statement_import_id")
    private StatementImport statementImport;

    @Column(name = "statement_ref", nullable = false, length = 128)
    private String statementRef;

    /** Reference the statement uses for the payment (our merchantReference). */
    @Column(name = "payment_ref", nullable = false, length = 128)
    private String paymentRef;

    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    @Column(nullable = false, length = 3)
    private String currency = Money.CURRENCY;

    @Column(name = "value_date", nullable = false)
    private LocalDate valueDate;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private ReconciliationStatus status;

    /** Payment this line matched, if any. */
    @Column(name = "matched_payment_id", columnDefinition = "uuid")
    private UUID matchedPaymentId;

    @Column(length = 1000)
    private String note;
}
