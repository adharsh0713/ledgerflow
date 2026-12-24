package com.ledgerflow.service;

import com.ledgerflow.domain.OutboxEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * v1 delivery: there is no email provider and no notification/export
 * consumer yet, so the worker's delivery step records one structured
 * log line per event and marks it DONE. That log line IS the v1
 * delivery record — it does not claim a notification was sent. The
 * payload carries ids and amounts only (OutboxService's write
 * contract), never secrets or card data, so logging it is safe.
 * A future consumer (email, export) replaces this class behind the
 * same {@link OutboxDelivery} interface; the claim/lease protocol
 * does not change.
 */
@Component
public class LoggingOutboxDelivery implements OutboxDelivery {

    private static final Logger log = LoggerFactory.getLogger(LoggingOutboxDelivery.class);

    @Override
    public void deliver(OutboxEvent event) {
        log.info("OUTBOX_DELIVERED event_id={} event_type={} tenant_id={} aggregate_type={} "
                + "aggregate_id={} attempt={} payload={}",
            event.getId(), event.getEventType(), event.getTenantId(),
            event.getAggregateType(), event.getAggregateId(),
            event.getAttemptCount(), event.getPayload());
    }
}
