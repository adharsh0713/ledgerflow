package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** One account in the chart of accounts. Seeded by Flyway V2. */
@Entity
@Table(name = "ledger_accounts")
@Getter @Setter @NoArgsConstructor
public class LedgerAccount extends BaseEntity {

    @Column(nullable = false, unique = true, length = 16)
    private String code;

    @Column(nullable = false, length = 128)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private AccountType type;

    public static final String PROCESSOR_RECEIVABLE = "1000";
    public static final String MERCHANT_PAYABLE = "2000";
    public static final String FEE_REVENUE = "3000";
    public static final String SETTLEMENT_CLEARING = "4000";
}
