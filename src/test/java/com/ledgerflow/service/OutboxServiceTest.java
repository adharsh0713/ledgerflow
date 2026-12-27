package com.ledgerflow.service;

import tools.jackson.databind.ObjectMapper;
import com.ledgerflow.domain.OutboxEvent;
import com.ledgerflow.repository.OutboxEventRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Claim/lease protocol (docs/OUTBOX.md) against mocked repositories.
 * The claim SQL cannot execute in a unit test, so its text is asserted
 * below; its semantics need a real PostgreSQL test.
 */
class OutboxServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-07T04:30:00Z");
    private static final String WORKER = "worker-1";
    private static final UUID EVENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000101");

    private final OutboxEventRepository repository = mock(OutboxEventRepository.class);
    private final OutboxService service = new OutboxService(repository, new ObjectMapper());

    private OutboxEvent event(String status, String claimedBy, Instant claimedUntil, int attempts) {
        OutboxEvent e = new OutboxEvent();
        e.setId(EVENT_ID);
        e.setTenantId(UUID.fromString("00000000-0000-0000-0000-000000000001"));
        e.setEventType("PAYMENT_CAPTURED");
        e.setAggregateType("Payment");
        e.setAggregateId("pay-1");
        e.setStatus(status);
        e.setClaimedBy(claimedBy);
        e.setClaimedUntil(claimedUntil);
        e.setAttemptCount(attempts);
        return e;
    }

    @Test
    void claimMarksClaimedWithLeaseAndIncrementsAttempts() {
        OutboxEvent pending = event("PENDING", null, null, 0);
        when(repository.findOldestClaimableForUpdate(NOW)).thenReturn(Optional.of(pending));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

        Optional<OutboxEvent> claimed = service.claimNext(WORKER, NOW);

        assertTrue(claimed.isPresent());
        assertEquals("CLAIMED", claimed.get().getStatus());
        assertEquals(WORKER, claimed.get().getClaimedBy());
        assertEquals(NOW.plusSeconds(300), claimed.get().getClaimedUntil());
        assertEquals(1, claimed.get().getAttemptCount());
    }

    @Test
    void claimReturnsEmptyWhenNothingClaimable() {
        when(repository.findOldestClaimableForUpdate(NOW)).thenReturn(Optional.empty());
        assertTrue(service.claimNext(WORKER, NOW).isEmpty());
        verify(repository, never()).save(any());
    }

    /**
     * Lease expiry allows reclaim: a CLAIMED event whose lease expired
     * (its worker crashed) is claimable again — the finder returns it
     * and the claim re-stamps it with a fresh lease and attempt count.
     */
    @Test
    void claimReclaimsExpiredLease() {
        OutboxEvent stale = event("CLAIMED", "dead-worker",
            NOW.minusSeconds(60), 2);
        when(repository.findOldestClaimableForUpdate(NOW)).thenReturn(Optional.of(stale));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

        Optional<OutboxEvent> claimed = service.claimNext(WORKER, NOW);

        assertTrue(claimed.isPresent());
        assertEquals(WORKER, claimed.get().getClaimedBy());
        assertEquals(NOW.plusSeconds(300), claimed.get().getClaimedUntil());
        assertEquals(3, claimed.get().getAttemptCount());
    }

    /**
     * The claim SQL itself cannot run without a DB, so assert its text:
     * oldest first, expired-lease predicate, SKIP LOCKED so workers
     * never block each other. If someone drops SKIP LOCKED this fails.
     */
    @Test
    void claimQuerySkipsLockedRowsAndHonoursLeaseExpiry() throws Exception {
        Method m = OutboxEventRepository.class
            .getMethod("findOldestClaimableForUpdate", Instant.class);
        String sql = m.getAnnotation(Query.class).value();
        assertTrue(sql.contains("FOR UPDATE SKIP LOCKED"), sql);
        assertTrue(sql.contains("claimed_until <= :now"), sql);
        assertTrue(sql.contains("ORDER BY created_at ASC"), sql);
        assertTrue(sql.contains("status = 'PENDING'"), sql);
        assertTrue(sql.contains("status = 'CLAIMED'"), sql);
    }

    @Test
    void completeMarksDoneWhenClaimedByThisWorker() {
        OutboxEvent claimed = event("CLAIMED", WORKER, NOW.plusSeconds(300), 1);
        when(repository.findById(EVENT_ID)).thenReturn(Optional.of(claimed));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

        assertTrue(service.complete(EVENT_ID, WORKER, NOW));
        assertEquals("DONE", claimed.getStatus());
        assertEquals(NOW, claimed.getProcessedAt());
    }

    /**
     * Regression test (red-green verified): a stale worker must never
     * overwrite a later result. With the claimed_by guard removed this
     * test fails — the event is marked DONE by the wrong worker.
     */
    @Test
    void completeRefusesWhenClaimedByAnotherWorker() {
        OutboxEvent claimed = event("CLAIMED", "worker-2", NOW.plusSeconds(300), 1);
        when(repository.findById(EVENT_ID)).thenReturn(Optional.of(claimed));

        assertFalse(service.complete(EVENT_ID, WORKER, NOW));
        assertEquals("CLAIMED", claimed.getStatus());
        assertNull(claimed.getProcessedAt());
        verify(repository, never()).save(any());
    }

    @Test
    void completeRefusesWhenNotClaimed() {
        OutboxEvent done = event("DONE", WORKER, NOW.plusSeconds(300), 1);
        done.setProcessedAt(NOW);
        when(repository.findById(EVENT_ID)).thenReturn(Optional.of(done));

        assertFalse(service.complete(EVENT_ID, WORKER, NOW));
        verify(repository, never()).save(any());
    }

    /**
     * Review finding (Minor 5): a failed delivery returns to PENDING
     * with a retry delay, not immediately claimable — a deterministically
     * failing delivery used to burn all 5 attempts in ~2.5 minutes.
     * The delay is exponential from the 30 s poll interval: 30 s after
     * the 1st attempt, 60 s after the 2nd, 120 s, 240 s. The claim
     * predicate already excludes PENDING rows whose claimed_until is
     * in the future, so no SQL change is needed. Red-green: on the old
     * code claimed_until is cleared (null), so the assertion fails.
     */
    @Test
    void failReturnsToPendingWithRetryBackoff() {
        OutboxEvent claimed = event("CLAIMED", WORKER, NOW.plusSeconds(300), 2);
        when(repository.findById(EVENT_ID)).thenReturn(Optional.of(claimed));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

        assertTrue(service.fail(EVENT_ID, WORKER, NOW));
        assertEquals("PENDING", claimed.getStatus());
        assertNull(claimed.getClaimedBy());
        assertEquals(NOW.plusSeconds(60), claimed.getClaimedUntil(),
            "after the 2nd attempt the retry delay is 30s x 2 = 60s");
        assertEquals(2, claimed.getAttemptCount());
    }

    @Test
    void failBackoffGrowsExponentially() {
        for (int attempts = 1; attempts <= 4; attempts++) {
            OutboxEvent claimed = event("CLAIMED", WORKER, NOW.plusSeconds(300), attempts);
            when(repository.findById(EVENT_ID)).thenReturn(Optional.of(claimed));
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
            assertTrue(service.fail(EVENT_ID, WORKER, NOW));
            assertEquals("PENDING", claimed.getStatus());
            long expectedSeconds = 30L << (attempts - 1);
            assertEquals(NOW.plusSeconds(expectedSeconds), claimed.getClaimedUntil(),
                "delay after attempt " + attempts + " must be 30s x 2^" + (attempts - 1));
        }
    }

    @Test
    void failAtFourthAttemptStillRetries() {
        OutboxEvent claimed = event("CLAIMED", WORKER, NOW.plusSeconds(300), 4);
        when(repository.findById(EVENT_ID)).thenReturn(Optional.of(claimed));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

        assertTrue(service.fail(EVENT_ID, WORKER));
        assertEquals("PENDING", claimed.getStatus());
    }

    @Test
    void failGoesFailedAfterFiveAttemptsAndIsNeverDeleted() {
        OutboxEvent claimed = event("CLAIMED", WORKER, NOW.plusSeconds(300), 5);
        when(repository.findById(EVENT_ID)).thenReturn(Optional.of(claimed));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

        assertTrue(service.fail(EVENT_ID, WORKER));
        assertEquals("FAILED", claimed.getStatus());
        verify(repository, never()).delete(any());
    }

    @Test
    void failRefusesWhenClaimedByAnotherWorker() {
        OutboxEvent claimed = event("CLAIMED", "worker-2", NOW.plusSeconds(300), 1);
        when(repository.findById(EVENT_ID)).thenReturn(Optional.of(claimed));

        assertFalse(service.fail(EVENT_ID, WORKER));
        assertEquals("CLAIMED", claimed.getStatus());
        verify(repository, never()).save(any());
    }
}
