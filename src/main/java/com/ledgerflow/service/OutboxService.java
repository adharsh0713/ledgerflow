package com.ledgerflow.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.ledgerflow.domain.OutboxEvent;
import com.ledgerflow.repository.OutboxEventRepository;
import com.ledgerflow.security.TenantContextHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Durable outbox (reliability §2): the write side joins the caller's
 * transaction (REQUIRED) so the event commits if and only if the
 * financial command commits, and the read side ({@link #claimNext},
 * {@link #complete}, {@link #fail}) implements the claim/lease protocol
 * in docs/OUTBOX.md for the {@code OutboxWorker}. The worker id is a
 * per-instance UUID (single-instance deployment); the lease is what
 * lets a second worker reclaim a crashed worker's event, not the id.
 *
 * <p>Delivery is at-least-once by design: a reclaimed event may be
 * delivered twice, so consumers dedupe on the event id.
 */
@Service
public class OutboxService {

    private static final Logger log = LoggerFactory.getLogger(OutboxService.class);

    /** How long a claim holds its event before another worker may reclaim it. */
    public static final Duration CLAIM_LEASE = Duration.ofMinutes(5);

    /** Failed deliveries after this many claims: FAILED, never deleted. */
    public static final int MAX_ATTEMPTS = 5;

    /**
     * Base retry delay after a failed delivery (review finding,
     * Minor 5). The delay doubles per attempt — 30 s after the 1st,
     * 60 s after the 2nd, 120 s, 240 s — so a deterministically failing
     * delivery no longer burns all 5 attempts in ~2.5 minutes. The
     * delay is stored in {@code claimed_until} on the PENDING row: the
     * claim predicate already excludes rows whose {@code claimed_until}
     * is in the future, so no SQL change is needed and a crashed worker
     * cannot strand the row (the time passes on its own).
     */
    public static final Duration RETRY_BACKOFF_BASE = Duration.ofSeconds(30);

    /** Retry delay after attempt {@code attemptCount} (1-based). */
    public static Duration retryDelayForAttempt(int attemptCount) {
        return RETRY_BACKOFF_BASE.multipliedBy(1L << Math.max(0, attemptCount - 1));
    }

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
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot serialise outbox payload", e);
        }
        event.setStatus("PENDING");
        return repository.save(event);
    }

    /**
     * Claim the oldest claimable event for {@code workerId}, in one
     * transaction: the row is selected {@code FOR UPDATE SKIP LOCKED} and
     * updated to CLAIMED with the lease and an incremented attempt count
     * before the transaction commits, so two workers can never claim the
     * same row. The caller must have the tenant pinned; RLS hides every
     * other tenant's rows. Empty when nothing is claimable right now.
     */
    @Transactional
    public Optional<OutboxEvent> claimNext(String workerId, Instant now) {
        return repository.findOldestClaimableForUpdate(now).map(event -> {
            event.setStatus("CLAIMED");
            event.setClaimedBy(workerId);
            event.setClaimedUntil(now.plus(CLAIM_LEASE));
            event.setAttemptCount(event.getAttemptCount() + 1);
            return repository.save(event);
        });
    }

    /**
     * Mark a claimed event DONE, but only if {@code workerId} still holds
     * the claim. A stale worker (its lease expired and another worker
     * reclaimed the event) must never overwrite the later result: a
     * mismatched claim returns false and changes nothing. The claim
     * fields are kept as the delivery record; {@code processed_at} is
     * the completion time.
     */
    @Transactional
    public boolean complete(UUID eventId, String workerId, Instant now) {
        Optional<OutboxEvent> found = repository.findById(eventId);
        if (found.isEmpty()) return false;
        OutboxEvent event = found.get();
        if (!"CLAIMED".equals(event.getStatus()) || !workerId.equals(event.getClaimedBy())) {
            log.warn("OUTBOX_STALE_COMPLETE event_id={} status={} claimed_by={} worker_id={} "
                    + "refusing to complete an event this worker no longer owns",
                eventId, event.getStatus(), event.getClaimedBy(), workerId);
            return false;
        }
        event.setStatus("DONE");
        event.setProcessedAt(now);
        repository.save(event);
        return true;
    }

    @Transactional
    public boolean fail(UUID eventId, String workerId) {
        return fail(eventId, workerId, Instant.now());
    }

    /**
     * Release a claimed event after a deliverable failure, but only if
     * {@code workerId} still holds the claim (same guard as
     * {@link #complete}). Below {@link #MAX_ATTEMPTS} the event goes back
     * to PENDING with a retry delay ({@link #retryDelayForAttempt},
     * stored in {@code claimed_until} so the claim predicate skips it
     * until the delay passes), instead of being immediately claimable.
     * At the limit it goes to FAILED and is never deleted: it is the
     * audit trail of what was owed, and the ERROR log line is the
     * operator's signal to look at it. Returns false when the claim had
     * already moved on.
     */
    @Transactional
    public boolean fail(UUID eventId, String workerId, Instant now) {
        Optional<OutboxEvent> found = repository.findById(eventId);
        if (found.isEmpty()) return false;
        OutboxEvent event = found.get();
        if (!"CLAIMED".equals(event.getStatus()) || !workerId.equals(event.getClaimedBy())) {
            log.warn("OUTBOX_STALE_FAIL event_id={} status={} claimed_by={} worker_id={} "
                    + "refusing to fail an event this worker no longer owns",
                eventId, event.getStatus(), event.getClaimedBy(), workerId);
            return false;
        }
        if (event.getAttemptCount() >= MAX_ATTEMPTS) {
            event.setStatus("FAILED");
            repository.save(event);
            log.error("OUTBOX_FAILED event_id={} event_type={} tenant_id={} aggregate_type={} "
                    + "aggregate_id={} attempts={} delivery failed after the maximum attempts; "
                    + "operator attention required, event retained for audit",
                event.getId(), event.getEventType(), event.getTenantId(),
                event.getAggregateType(), event.getAggregateId(), event.getAttemptCount());
            return true;
        }
        event.setStatus("PENDING");
        event.setClaimedBy(null);
        event.setClaimedUntil(now.plus(retryDelayForAttempt(event.getAttemptCount())));
        repository.save(event);
        log.warn("OUTBOX_DELIVERY_FAILED event_id={} event_type={} tenant_id={} attempt={} "
                + "retry_after_seconds={} delivery failed; event returned to PENDING for retry",
            event.getId(), event.getEventType(), event.getTenantId(), event.getAttemptCount(),
            retryDelayForAttempt(event.getAttemptCount()).toSeconds());
        return true;
    }
}
