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

/** One debit OR credit line of a journal entry (never both on one line). */
@Entity
@Table(name = "journal_entry_lines")
@Getter @Setter @NoArgsConstructor
public class JournalEntryLine extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "journal_entry_id")
    private JournalEntry entry;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "ledger_account_id")
    private LedgerAccount account;

    @Column(name = "debit_paise", nullable = false)
    private long debitPaise = 0;

    @Column(name = "credit_paise", nullable = false)
    private long creditPaise = 0;

    @Column(length = 500)
    private String description;
}
