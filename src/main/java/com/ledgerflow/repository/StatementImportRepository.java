package com.ledgerflow.repository;

import com.ledgerflow.domain.StatementImport;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface StatementImportRepository extends JpaRepository<StatementImport, UUID> {
    Optional<StatementImport> findByTenantIdAndFileHash(UUID tenantId, String fileHash);
    Optional<StatementImport> findByTenantIdAndId(UUID tenantId, UUID id);
}
