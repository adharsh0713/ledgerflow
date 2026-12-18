package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.util.UUID;

/** One account in the chart of accounts. Seeded by Flyway V2 (default
 *  tenant); every new tenant gets its own copy of the chart. */
@Entity
@Table(name = "ledger_accounts",
       uniqueConstraints = @UniqueConstraint(
           name = "uq_account_tenant_code",
           columnNames = {"tenant_id", "code"}))
@Getter @Setter @NoArgsConstructor
public class LedgerAccount extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(nullable = false, length = 16)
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
