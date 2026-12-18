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

import java.time.Instant;
import java.util.UUID;

/** Auditable record of one exact, unambiguous match. */
@Entity
@Table(name = "reconciliation_matches")
@Getter @Setter @NoArgsConstructor
public class ReconciliationMatch extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "statement_line_id")
    private StatementLine statementLine;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "payment_id")
    private Payment payment;

    @Column(name = "match_type", nullable = false, length = 32)
    private String matchType = "EXACT";

    @Column(name = "matched_at", nullable = false)
    private Instant matchedAt = Instant.now();
}
