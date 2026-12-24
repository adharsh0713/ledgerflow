package com.ledgerflow.service;

import com.ledgerflow.domain.OutboxEvent;
import com.ledgerflow.domain.Tenant;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.TenantContextHolder;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Outbox worker (docs/OUTBOX.md): polls for claimable events and drives
 * them through the claim/lease protocol — claim in one transaction,
 * deliver outside any transaction, complete (or fail) in one
 * transaction, each step guarded so a stale worker can never overwrite
 * a later result.
 *
 * <p>Tenancy: {@code outbox_events} is RLS-protected, so the worker
 * iterates tenants and pins {@link TenantContextHolder} per tenant
 * before claiming; a connection checked out without a pinned tenant
 * sees no rows (fail closed). Within a tenant the oldest claimable
 * event goes first; across tenants the poll takes tenants in registry
 * order, up to {@code batch-size} events per poll in total. The
 * {@code tenants} table itself has no RLS policy, so listing it needs
 * no tenant context.
 *
 * <p>Worker id: a random UUID generated once at startup. That is the
 * whole identity scheme for the single-instance deployment — the lease
 * (5 minutes, {@link OutboxService#CLAIM_LEASE}), not the id, is what
 * makes reclaim safe, so a restart simply gets a new id and reclaims
 * expired leases. A multi-instance deployment keeps working: two
 * workers with different ids never claim the same row
 * ({@code FOR UPDATE SKIP LOCKED}), and the complete/fail guard
 * rejects the loser.
 *
 * <p>Scheduling is {@code fixedDelay}: a slow poll never overlaps
 * itself. One tenant throwing (DB error on claim) is logged and the
 * poll continues with the next tenant; a delivery failure returns
 * that event to PENDING and the poll continues with the next event.
 */
@Component
@ConditionalOnProperty(prefix = "ledgerflow.outbox", name = "enabled",
    havingValue = "true", matchIfMissing = true)
public class OutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxWorker.class);

    private final OutboxService outboxService;
    private final OutboxDelivery delivery;
    private final TenantRepository tenantRepository;
    private final Clock clock;
    private final OutboxProperties properties;
    private final String workerId;

    @Autowired
    public OutboxWorker(OutboxService outboxService, OutboxDelivery delivery,
                        TenantRepository tenantRepository, Clock clock,
                        OutboxProperties properties) {
        this(outboxService, delivery, tenantRepository, clock, properties,
            UUID.randomUUID().toString());
    }

    /** Package-private: tests pin the worker id so claims can be asserted exactly. */
    OutboxWorker(OutboxService outboxService, OutboxDelivery delivery,
                 TenantRepository tenantRepository, Clock clock,
                 OutboxProperties properties, String workerId) {
        this.outboxService = outboxService;
        this.delivery = delivery;
        this.tenantRepository = tenantRepository;
        this.clock = clock;
        this.properties = properties;
        this.workerId = workerId;
    }

    @PostConstruct
    void logStartup() {
        log.info("OUTBOX_WORKER_STARTED worker_id={} poll_interval_ms={} batch_size={}",
            workerId, properties.pollIntervalMs(), properties.batchSize());
    }

    @Scheduled(fixedDelayString = "${ledgerflow.outbox.poll-interval-ms:30000}")
    public void poll() {
        if (!properties.enabled()) return; // belt & braces: the bean is also conditional
        int remaining = properties.batchSize();
        for (Tenant tenant : tenantRepository.findAll()) {
            if (remaining <= 0) break;
            TenantContextHolder.set(tenant.getId());
            try {
                while (remaining > 0) {
                    Optional<OutboxEvent> claimed =
                        outboxService.claimNext(workerId, Instant.now(clock));
                    if (claimed.isEmpty()) break;
                    remaining--;
                    process(claimed.get());
                }
            } catch (RuntimeException e) {
                // A claim failure for one tenant (DB error) must not stall
                // every other tenant's events for this poll.
                log.error("OUTBOX_POLL_FAILED tenant_id={} error={}",
                    tenant.getId(), e.toString(), e);
            } finally {
                TenantContextHolder.clear();
            }
        }
    }

    private void process(OutboxEvent event) {
        try {
            delivery.deliver(event);
        } catch (Exception e) {
            log.warn("OUTBOX_DELIVERY_ERROR event_id={} event_type={} attempt={} error={}",
                event.getId(), event.getEventType(), event.getAttemptCount(), e.toString());
            failQuietly(event);
            return;
        }
        try {
            if (!outboxService.complete(event.getId(), workerId, Instant.now(clock))) {
                // The lease expired mid-delivery and another worker
                // reclaimed the event: its delivery stands, ours is the
                // duplicate at-least-once allows. Never force DONE.
                log.warn("OUTBOX_STALE_COMPLETE event_id={} event_type={} "
                        + "claim moved to another worker during delivery; leaving its result alone",
                    event.getId(), event.getEventType());
            }
        } catch (RuntimeException e) {
            // Delivery already happened; the event stays CLAIMED until
            // its lease expires, then it is reclaimed and redelivered
            // (at-least-once). Do not let one stuck completion stall
            // the rest of the poll.
            log.error("OUTBOX_COMPLETE_FAILED event_id={} error={}",
                event.getId(), e.toString(), e);
        }
    }

    private void failQuietly(OutboxEvent event) {
        try {
            outboxService.fail(event.getId(), workerId);
        } catch (RuntimeException e) {
            log.error("OUTBOX_FAIL_FAILED event_id={} error={}",
                event.getId(), e.toString(), e);
        }
    }
}
