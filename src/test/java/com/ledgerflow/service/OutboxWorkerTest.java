package com.ledgerflow.service;

import com.ledgerflow.domain.OutboxEvent;
import com.ledgerflow.domain.Tenant;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.TenantContextHolder;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Scheduler orchestration against mocks — no live DB, no Spring context. */
class OutboxWorkerTest {

    private static final Instant NOW = Instant.parse("2026-12-07T04:30:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String WORKER = "worker-1";
    private static final UUID TENANT_A = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID TENANT_B = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID EVENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000101");

    private final OutboxService outboxService = mock(OutboxService.class);
    private final OutboxDelivery delivery = mock(OutboxDelivery.class);
    private final TenantRepository tenants = mock(TenantRepository.class);
    private final OutboxProperties properties = new OutboxProperties();

    private OutboxWorker worker() {
        return new OutboxWorker(outboxService, delivery, tenants, CLOCK, properties, WORKER);
    }

    private Tenant tenant(UUID id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    private OutboxEvent event() {
        OutboxEvent e = new OutboxEvent();
        e.setId(EVENT_ID);
        e.setTenantId(TENANT_A);
        e.setEventType("PAYMENT_CAPTURED");
        e.setAggregateType("Payment");
        e.setAggregateId("pay-1");
        e.setStatus("CLAIMED");
        e.setClaimedBy(WORKER);
        e.setAttemptCount(1);
        return e;
    }

    @Test
    void pollDeliversAndCompletesClaimedEvent() throws Exception {
        OutboxEvent e = event();
        when(tenants.findAll()).thenReturn(List.of(tenant(TENANT_A)));
        when(outboxService.claimNext(WORKER, NOW))
            .thenReturn(Optional.of(e), Optional.empty());
        when(outboxService.complete(EVENT_ID, WORKER, NOW)).thenReturn(true);

        worker().poll();

        verify(delivery).deliver(e);
        verify(outboxService).complete(EVENT_ID, WORKER, NOW);
        verify(outboxService, never()).fail(any(), any());
        assertNull(TenantContextHolder.getRaw(), "tenant holder must be cleared after the poll");
    }

    @Test
    void pollStopsAtBatchSize() throws Exception {
        properties.setBatchSize(1);
        OutboxEvent e = event();
        when(tenants.findAll()).thenReturn(List.of(tenant(TENANT_A)));
        when(outboxService.claimNext(WORKER, NOW)).thenReturn(Optional.of(e));

        worker().poll();

        verify(outboxService, times(1)).claimNext(WORKER, NOW);
        verify(delivery, times(1)).deliver(e);
    }

    @Test
    void pollVisitsEveryTenantEvenWhenNothingIsClaimable() throws Exception {
        when(tenants.findAll()).thenReturn(List.of(tenant(TENANT_A), tenant(TENANT_B)));
        when(outboxService.claimNext(WORKER, NOW)).thenReturn(Optional.empty());

        worker().poll();

        verify(outboxService, times(2)).claimNext(WORKER, NOW);
        verify(delivery, never()).deliver(any());
    }

    @Test
    void pollReturnsFailedDeliveryToPendingInsteadOfCompleting() throws Exception {
        OutboxEvent e = event();
        when(tenants.findAll()).thenReturn(List.of(tenant(TENANT_A)));
        when(outboxService.claimNext(WORKER, NOW))
            .thenReturn(Optional.of(e), Optional.empty());
        doThrow(new RuntimeException("consumer down")).when(delivery).deliver(e);

        worker().poll();

        verify(outboxService).fail(EVENT_ID, WORKER);
        verify(outboxService, never()).complete(any(), any(), any());
    }

    @Test
    void pollContinuesPastATenantWhoseClaimThrows() throws Exception {
        OutboxEvent e = event();
        when(tenants.findAll()).thenReturn(List.of(tenant(TENANT_A), tenant(TENANT_B)));
        when(outboxService.claimNext(WORKER, NOW))
            .thenThrow(new RuntimeException("db blip"))
            .thenReturn(Optional.of(e), Optional.empty());
        when(outboxService.complete(EVENT_ID, WORKER, NOW)).thenReturn(true);

        worker().poll();

        verify(delivery).deliver(e);
        verify(outboxService).complete(EVENT_ID, WORKER, NOW);
    }

    @Test
    void pollDoesNothingWhenDisabled() {
        properties.setEnabled(false);

        worker().poll();

        verify(tenants, never()).findAll();
        verify(outboxService, never()).claimNext(any(), any());
    }

    @Test
    void pollDoesNothingWithNoTenants() {
        when(tenants.findAll()).thenReturn(List.of());

        worker().poll();

        verify(outboxService, never()).claimNext(any(), any());
    }

    @Test
    void pollLeavesStaleCompletionAlone() throws Exception {
        OutboxEvent e = event();
        when(tenants.findAll()).thenReturn(List.of(tenant(TENANT_A)));
        when(outboxService.claimNext(WORKER, NOW))
            .thenReturn(Optional.of(e), Optional.empty());
        when(outboxService.complete(EVENT_ID, WORKER, NOW)).thenReturn(false);

        worker().poll();

        // Delivered once; complete refused (reclaimed mid-delivery).
        // The worker must not force DONE or fail the event.
        verify(delivery).deliver(e);
        verify(outboxService, never()).fail(any(), any());
    }
}
