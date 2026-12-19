package com.ledgerflow.repository;

import com.ledgerflow.domain.OutboxEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {
    List<OutboxEvent> findByTenantIdAndStatusOrderByCreatedAtAsc(UUID tenantId, String status);
}
