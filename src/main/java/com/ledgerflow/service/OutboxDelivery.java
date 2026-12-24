package com.ledgerflow.service;

import com.ledgerflow.domain.OutboxEvent;

/**
 * The non-transactional delivery step of the outbox protocol: called
 * with a claimed event, outside any database transaction, and expected
 * to be idempotent — delivery is at-least-once, so a reclaimed event
 * may be delivered twice and the consumer must dedupe on the event id.
 * A throw means "deliverable failure": the worker returns the event to
 * PENDING for retry (or FAILED after {@link OutboxService#MAX_ATTEMPTS}
 * claims).
 */
public interface OutboxDelivery {

    void deliver(OutboxEvent event) throws Exception;
}
