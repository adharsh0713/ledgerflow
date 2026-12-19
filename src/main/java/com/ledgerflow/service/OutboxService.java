package com.ledgerflow.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerflow.domain.OutboxEvent;
import com.ledgerflow.repository.OutboxEventRepository;
import com.ledgerflow.security.TenantContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * Durable outbox, write side only (reliability §2).
 *
 * <p>{@link #write} joins the caller's transaction (REQUIRED): the event
 * is committed if and only if the financial command commits, and rolls
 * back with it. There is no worker or scheduler reading this table in
 * Phase 2 — the claim/lease protocol a future worker must follow is
 * defined in docs/OUTBOX.md. Financial commands must never depend on
 * the worker having run; the outbox only records that later
 * non-transactional work (notifications, exports) is owed.
 */
@Service
public class OutboxService {

    private final OutboxEventRepository repository;
    private final ObjectMapper objectMapper;

    public OutboxService(OutboxEventRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public OutboxEvent write(String eventType, String aggregateType, String aggregateId,
                             Map<String, Object> payload) {
        OutboxEvent event = new OutboxEvent();
        event.setTenantId(TenantContextHolder.get());
        event.setEventType(eventType);
        event.setAggregateType(aggregateType);
        event.setAggregateId(aggregateId);
        try {
            event.setPayload(objectMapper.writeValueAsString(payload));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise outbox payload", e);
        }
        event.setStatus("PENDING");
        return repository.save(event);
    }
}
