package com.ledgerflow.domain;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A balanced journal entry. Immutable once posted: there is no update
 * endpoint and no service mutates a posted entry, and since Phase 5
 * the database enforces it too (V8 trigger
 * {@code trg_journal_entries_immutable} on this table and
 * {@code trg_journal_entry_lines_immutable} on the lines — any UPDATE
 * or DELETE raises). Corrections are made only with a reversing /
 * compensating entry (see LedgerService).
 */
@Entity
@Table(name = "journal_entries",
       uniqueConstraints = @UniqueConstraint(
           name = "uq_journal_tenant_entry_ref",
           columnNames = {"tenant_id", "entry_ref"}))
@Getter @Setter @NoArgsConstructor
public class JournalEntry extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    /** Human-readable reference, e.g. "JE-20261203-0001". Unique per tenant. */
    @Column(name = "entry_ref", nullable = false, length = 64)
    private String entryRef;

    /** What business event caused this entry: PAYMENT / SETTLEMENT / REVERSAL. */
    @Column(name = "business_type", nullable = false, length = 32)
    private String businessType;

    /** Id of the payment / settlement batch this entry belongs to. */
    @Column(name = "business_ref", nullable = false, length = 128)
    private String businessRef;

    @Column(nullable = false, length = 3)
    private String currency = Money.CURRENCY;

    /** POSTED only in v1. */
    @Column(nullable = false, length = 32)
    private String status = "POSTED";

    @Column(name = "posted_at", nullable = false)
    private Instant postedAt = Instant.now();

    @Column(length = 500)
    private String description;

    @OneToMany(mappedBy = "entry", cascade = CascadeType.ALL, orphanRemoval = true,
               fetch = FetchType.LAZY)
    private List<JournalEntryLine> lines = new ArrayList<>();

    public long totalDebits() {
        return lines.stream().mapToLong(JournalEntryLine::getDebitPaise).sum();
    }

    public long totalCredits() {
        return lines.stream().mapToLong(JournalEntryLine::getCreditPaise).sum();
    }

    public boolean isBalanced() {
        return totalDebits() == totalCredits();
    }
}
