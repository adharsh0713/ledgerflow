package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * Durable outbox event (reliability §2), written inside the same
 * transaction as the financial command that caused it, for later
 * non-transactional work (notifications, exports).
 *
 * <p>Write side only in Phase 2: no worker or scheduler reads this table
 * yet. The claim/lease protocol a future worker must follow is defined
 * in docs/OUTBOX.md, and the columns it needs (claimed_by,
 * claimed_until, attempt_count, processed_at) already exist here so the
 * protocol does not need a schema change later. A consumer must treat
 * delivery as at-least-once and dedupe on the event id.
 */
@Entity
@Table(name = "outbox_events")
@Getter @Setter @NoArgsConstructor
public class OutboxEvent extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    /** e.g. PAYMENT_CAPTURED, PAYMENT_REFUNDED, SETTLEMENT_CREATED, STATEMENT_IMPORTED. */
    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    /** Aggregate the event is about, e.g. "Payment" / "SettlementBatch". */
    @Column(name = "aggregate_type", nullable = false, length = 64)
    private String aggregateType;

    /** Id of that aggregate, as a string. No FK: the outbox must never
     *  block on aggregate-table ordering, and events survive their
     *  aggregate's lifecycle. */
    @Column(name = "aggregate_id", nullable = false, length = 128)
    private String aggregateId;

    /** JSON payload (ids and amounts only; never secrets or card data). */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String payload = "{}";

    /** PENDING / CLAIMED / DONE / FAILED. Written PENDING; the future
     *  worker moves it through CLAIMED to DONE or FAILED. */
    @Column(nullable = false, length = 32)
    private String status = "PENDING";

    /** Delivery attempts by the future worker (0 until it exists). */
    @Column(name = "attempt_count", nullable = false)
    private int attemptCount = 0;

    /** Worker instance holding the lease, while CLAIMED. */
    @Column(name = "claimed_by", length = 128)
    private String claimedBy;

    /** Lease expiry: a CLAIMED event whose lease expired may be reclaimed. */
    @Column(name = "claimed_until")
    private Instant claimedUntil;

    /** When the event was successfully processed (DONE). */
    @Column(name = "processed_at")
    private Instant processedAt;
}
