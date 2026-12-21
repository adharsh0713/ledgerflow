package com.ledgerflow.domain;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** One imported external statement file. Identified by the SHA-256 hash of
 *  its bytes: re-importing the same file returns the original import and
 *  has no duplicate financial effect. File identity is per tenant. */
@Entity
@Table(name = "statement_imports",
       uniqueConstraints = @UniqueConstraint(
           name = "uq_import_tenant_file_hash",
           columnNames = {"tenant_id", "file_hash"}))
@Getter @Setter @NoArgsConstructor
public class StatementImport extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(name = "file_name", nullable = false, length = 255)
    private String fileName;

    /** SHA-256 hex of the file bytes. Unique per tenant: reimport is idempotent. */
    @Column(name = "file_hash", nullable = false, length = 64)
    private String fileHash;

    @Column(nullable = false, length = 32)
    private String status = "IMPORTED";

    @Column(name = "total_rows", nullable = false)
    private int totalRows = 0;

    @Column(name = "matched_count", nullable = false)
    private int matchedCount = 0;

    @Column(name = "exception_count", nullable = false)
    private int exceptionCount = 0;

    @Column(name = "imported_by", length = 128)
    private String importedBy;

    /**
     * Phase 3 import progress (V7). The import runs in bounded batches,
     * each in its own short transaction, and persists progress after every
     * batch, so a failure leaves a resume point instead of rolling the
     * whole file back. Status: IN_PROGRESS / COMPLETED / FAILED
     * (pre-V7 rows were backfilled from 'IMPORTED' to 'COMPLETED').
     */
    @Column(name = "processed_rows", nullable = false)
    private int processedRows = 0;

    /** Exception rows NOT created because the per-import cap was reached. */
    @Column(name = "suppressed_exception_count", nullable = false)
    private int suppressedExceptionCount = 0;

    /** Failure reason for a FAILED import, capped at 1000 chars by the service. */
    @Column(name = "error_message", length = 1000)
    private String errorMessage;

    @OneToMany(mappedBy = "statementImport", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<StatementLine> lines = new ArrayList<>();
}
