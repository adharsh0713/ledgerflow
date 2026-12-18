package com.ledgerflow.repository;

import com.ledgerflow.domain.TenantInvitation;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TenantInvitationRepository extends JpaRepository<TenantInvitation, UUID> {
    Optional<TenantInvitation> findByTokenHash(String tokenHash);
    List<TenantInvitation> findByTenantId(UUID tenantId);
    List<TenantInvitation> findByTenantIdAndStatus(UUID tenantId, String status);
}
