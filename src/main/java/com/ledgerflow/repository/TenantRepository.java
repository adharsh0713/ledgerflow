package com.ledgerflow.repository;

import com.ledgerflow.domain.Tenant;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TenantRepository extends JpaRepository<Tenant, UUID> {
    Optional<Tenant> findBySlug(String slug);

    /** Expired demo sandboxes awaiting purge (V10 cleanup scan). */
    List<Tenant> findBySandboxTrueAndExpiresAtLessThanEqual(Instant cutoff);
}
