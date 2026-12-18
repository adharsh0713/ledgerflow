package com.ledgerflow.repository;

import com.ledgerflow.domain.TenantMembership;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TenantMembershipRepository extends JpaRepository<TenantMembership, UUID> {
    Optional<TenantMembership> findByTenantIdAndUserId(UUID tenantId, UUID userId);
    List<TenantMembership> findByUserId(UUID userId);
    List<TenantMembership> findByTenantId(UUID tenantId);
    List<TenantMembership> findByTenantIdAndStatus(UUID tenantId, String status);
    long countByTenantIdAndRoleAndStatus(UUID tenantId, String role, String status);
}
