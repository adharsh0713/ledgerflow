package com.ledgerflow.repository;

import com.ledgerflow.domain.AuditLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface AuditLogRepository extends JpaRepository<AuditLog, UUID> {
    Page<AuditLog> findByTenantIdOrderByCreatedAtDesc(UUID tenantId, Pageable pageable);
    Page<AuditLog> findByTenantIdAndActionOrderByCreatedAtDesc(UUID tenantId, String action, Pageable pageable);
    Page<AuditLog> findByTenantIdIsNullOrderByCreatedAtDesc(Pageable pageable);
    Page<AuditLog> findByActionInOrderByCreatedAtDesc(java.util.List<String> actions, Pageable pageable);
}
