package com.ledgerflow.domain;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

/**
 * One imported external statement file. Identified by the SHA-256 hash of
 * its bytes: re-importing the same file returns the original import and
 * has no duplicate financial effect.
 */
@Entity
@Table(name = "statement_imports")
@Getter @Setter @NoArgsConstructor
public class StatementImport extends BaseEntity {

    @Column(name = "file_name", nullable = false, length = 255)
    private String fileName;

    /** SHA-256 hex of the file bytes. Unique: reimport is idempotent. */
    @Column(name = "file_hash", nullable = false, unique = true, length = 64)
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

    @OneToMany(mappedBy = "statementImport", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<StatementLine> lines = new ArrayList<>();
}
