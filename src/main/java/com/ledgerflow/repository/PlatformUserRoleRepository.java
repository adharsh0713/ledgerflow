package com.ledgerflow.repository;

import com.ledgerflow.domain.PlatformUserRole;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface PlatformUserRoleRepository extends JpaRepository<PlatformUserRole, UUID> {
    List<PlatformUserRole> findByUserId(UUID userId);
}
