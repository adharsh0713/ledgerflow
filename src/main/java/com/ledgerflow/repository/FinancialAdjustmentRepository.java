package com.ledgerflow.repository;

import com.ledgerflow.domain.FinancialAdjustment;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface FinancialAdjustmentRepository extends JpaRepository<FinancialAdjustment, UUID> {
    List<FinancialAdjustment> findByTenantIdAndStatus(UUID tenantId, String status);
    List<FinancialAdjustment> findByTenantId(UUID tenantId);
    Optional<FinancialAdjustment> findByTenantIdAndId(UUID tenantId, UUID id);
}
