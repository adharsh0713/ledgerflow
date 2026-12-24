package com.ledgerflow.repository;

import com.ledgerflow.domain.OutboxEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {
    List<OutboxEvent> findByTenantIdAndStatusOrderByCreatedAtAsc(UUID tenantId, String status);

    /**
     * Oldest event this worker may claim, row-locked for the caller's
     * transaction. The predicate covers the two claimable shapes in
     * docs/OUTBOX.md: a PENDING event (never claimed, or failed back to
     * PENDING with its lease released) and a CLAIMED event whose lease
     * has expired (its worker crashed or stalled — reclaim is the whole
     * point of the lease). A CLAIMED event inside a live lease is never
     * returned. {@code FOR UPDATE SKIP LOCKED} means concurrent workers
     * never block on each other's rows: a row locked by another worker's
     * in-flight claim is skipped, not waited on. The lock is held until
     * the caller's transaction commits, so the claim (select + status
     * update in OutboxService) is atomic. RLS applies: the caller must
     * have the tenant pinned (TenantContextHolder) or no rows match.
     */
    @Query(value = "SELECT * FROM outbox_events "
        + "WHERE (status = 'PENDING' OR status = 'CLAIMED') "
        + "AND (claimed_until IS NULL OR claimed_until <= :now) "
        + "ORDER BY created_at ASC, id ASC LIMIT 1 FOR UPDATE SKIP LOCKED",
        nativeQuery = true)
    Optional<OutboxEvent> findOldestClaimableForUpdate(@Param("now") Instant now);
}
