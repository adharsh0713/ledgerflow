package com.ledgerflow.domain;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A balanced journal entry. Immutable once posted: there is no update
 * endpoint and no service mutates a posted entry. Corrections are made
 * only with a reversing / compensating entry (see LedgerService).
 */
@Entity
@Table(name = "journal_entries")
@Getter @Setter @NoArgsConstructor
public class JournalEntry extends BaseEntity {

    /** Human-readable reference, e.g. "JE-20261203-0001". Unique. */
    @Column(name = "entry_ref", nullable = false, unique = true, length = 64)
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
