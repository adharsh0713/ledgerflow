package com.ledgerflow.repository;

import com.ledgerflow.domain.TenantEntitlement;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface TenantEntitlementRepository extends JpaRepository<TenantEntitlement, UUID> {
    Optional<TenantEntitlement> findByTenantId(UUID tenantId);
}
