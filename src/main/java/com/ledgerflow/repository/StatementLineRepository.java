package com.ledgerflow.repository;

import com.ledgerflow.domain.StatementLine;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface StatementLineRepository extends JpaRepository<StatementLine, UUID> {
    /** Phase 3: clean the staged rows of a failed import so a retry restarts clean. */
    void deleteByStatementImportId(UUID importId);
}
