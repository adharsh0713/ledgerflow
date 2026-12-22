package com.ledgerflow.service;

import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.dto.Dtos.CursorPageResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.TenantContextResolver;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3: keyset (cursor) pagination for the payment timeline.
 * Pages are stable under concurrent inserts (offset pages skip/repeat),
 * the cursor round-trips, and an invalid cursor is a 400.
 */
class PaymentTimelineTest {

    private final UUID tenantId = UUID.randomUUID();
    private final UUID merchantId = UUID.randomUUID();

    private Payment payment(String ref, Instant createdAt) {
        Payment p = new Payment();
        p.setId(UUID.randomUUID());
        p.setCreatedAt(createdAt);
        com.ledgerflow.domain.Merchant merchant = new com.ledgerflow.domain.Merchant();
        merchant.setId(merchantId);
        p.setMerchant(merchant);
        p.setMerchantReference(ref);
        p.setAmountPaise(10000);
        p.setCurrency("INR");
        p.setStatus(PaymentStatus.CAPTURED);
        return p;
    }

    private PaymentService service(PaymentRepository repo) {
        TenantContextResolver resolver = mock(TenantContextResolver.class);
        when(resolver.resolveTenantId()).thenReturn(tenantId);
        MerchantScopeService scope = mock(MerchantScopeService.class);
        when(scope.assignedMerchantIds(tenantId)).thenReturn(null); // operator: not merchant-scoped
        return new PaymentService(repo, null, null, null, null, null, null,
            resolver, mock(AuthorizationService.class), scope, null, null,
            java.time.Clock.systemUTC(), null);
    }

    @Test
    void firstPageReturnsNextCursorWhenFull() {
        PaymentRepository repo = mock(PaymentRepository.class);
        Payment p1 = payment("PAY-1", Instant.parse("2026-12-01T00:00:00Z"));
        Payment p2 = payment("PAY-2", Instant.parse("2026-12-01T00:00:01Z"));
        when(repo.findTimelineFirst(eq(tenantId), eq(merchantId), eq(null), any()))
            .thenReturn(List.of(p1, p2));

        CursorPageResponse<?> page = service(repo)
            .listPaymentsTimeline(merchantId, null, null, 2);

        assertEquals(2, page.content().size());
        assertNotNull(page.nextCursor(), "a full page must offer a next cursor");
        // The cursor decodes to the last row's (createdAt, id).
        String raw = new String(java.util.Base64.getUrlDecoder().decode(page.nextCursor()),
            java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(raw.startsWith("2026-12-01T00:00:01Z|"),
            "cursor must carry the last row's createdAt at full precision");
        assertTrue(raw.endsWith(p2.getId().toString()));
    }

    @Test
    void lastPartialPageHasNoNextCursor() {
        PaymentRepository repo = mock(PaymentRepository.class);
        when(repo.findTimelineFirst(eq(tenantId), eq(merchantId), eq(null), any()))
            .thenReturn(List.of(payment("PAY-1", Instant.parse("2026-12-01T00:00:00Z"))));

        CursorPageResponse<?> page = service(repo)
            .listPaymentsTimeline(merchantId, null, null, 20);

        assertEquals(1, page.content().size());
        assertNull(page.nextCursor(), "a partial page is the end of the timeline");
    }

    @Test
    void cursorContinuesAfterTheLastRowSeen() {
        PaymentRepository repo = mock(PaymentRepository.class);
        Payment p1 = payment("PAY-1", Instant.parse("2026-12-01T00:00:00Z"));
        String cursor = PaymentService.encodeCursor(p1);
        Payment p2 = payment("PAY-2", Instant.parse("2026-12-01T00:00:01Z"));
        when(repo.findTimelineAfter(eq(tenantId), eq(merchantId), eq(null),
            eq(p1.getCreatedAt()), eq(p1.getId()), any()))
            .thenReturn(List.of(p2));

        CursorPageResponse<?> page = service(repo)
            .listPaymentsTimeline(merchantId, null, cursor, 20);

        assertEquals(1, page.content().size());
        assertEquals("PAY-2", ((com.ledgerflow.dto.Dtos.PaymentResponse) page.content().get(0)).merchantReference());
        verify(repo).findTimelineAfter(eq(tenantId), eq(merchantId), eq(null),
            eq(p1.getCreatedAt()), eq(p1.getId()), eq(PageRequest.of(0, 20)));
    }

    @Test
    void subMillisecondCursorRoundTripsExactly() {
        // Regression: epoch-millis truncation re-admitted the cursor row
        // (real createdAt has microsecond precision), repeating the last
        // row of every page. The exact instant must reach the query.
        PaymentRepository repo = mock(PaymentRepository.class);
        Instant createdAt = Instant.parse("2026-12-01T00:00:00.123456Z");
        Payment p1 = payment("PAY-1", createdAt);
        String cursor = PaymentService.encodeCursor(p1);
        when(repo.findTimelineAfter(eq(tenantId), eq(merchantId), eq(null),
            eq(createdAt), eq(p1.getId()), any()))
            .thenReturn(List.of());
        service(repo).listPaymentsTimeline(merchantId, null, cursor, 20);
        verify(repo).findTimelineAfter(eq(tenantId), eq(merchantId), eq(null),
            eq(createdAt), eq(p1.getId()), eq(PageRequest.of(0, 20)));
    }

    @Test
    void legacyEpochMillisCursorStillDecodes() {
        PaymentRepository repo = mock(PaymentRepository.class);
        UUID id = UUID.randomUUID();
        String raw = "1796083201000|" + id;
        String cursor = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        when(repo.findTimelineAfter(eq(tenantId), eq(merchantId), eq(null),
            eq(Instant.ofEpochMilli(1796083201000L)), eq(id), any()))
            .thenReturn(List.of());
        service(repo).listPaymentsTimeline(merchantId, null, cursor, 20);
        verify(repo).findTimelineAfter(eq(tenantId), eq(merchantId), eq(null),
            eq(Instant.ofEpochMilli(1796083201000L)), eq(id), eq(PageRequest.of(0, 20)));
    }

    @Test
    void invalidCursorIs400() {
        PaymentRepository repo = mock(PaymentRepository.class);
        ApiException ex = assertThrows(ApiException.class, () ->
            service(repo).listPaymentsTimeline(merchantId, null, "not-a-cursor!!", 20));
        assertEquals(400, ex.getStatus().value());
    }

    @Test
    void oversizedTimelinePageIsClamped() {
        PaymentRepository repo = mock(PaymentRepository.class);
        when(repo.findTimelineFirst(eq(tenantId), eq(merchantId), eq(null), any()))
            .thenReturn(List.of());
        CursorPageResponse<?> page = service(repo)
            .listPaymentsTimeline(merchantId, null, null, 1_000_000);
        assertEquals(100, page.size());
        verify(repo).findTimelineFirst(eq(tenantId), eq(merchantId), eq(null), eq(PageRequest.of(0, 100)));
    }
}
