package com.ledgerflow.service;

import com.ledgerflow.domain.Merchant;
import com.ledgerflow.domain.SettlementBatch;
import com.ledgerflow.domain.SettlementStatus;
import com.ledgerflow.dto.Dtos.CursorPageResponse;
import com.ledgerflow.dto.Dtos.SettlementSummaryResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.PayoutAttemptRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextResolver;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * GET /api/v1/settlements — newest-first keyset
 * list with payments-list merchant scoping and one-query payout
 * state (latest attempt status or "NONE").
 */
class SettlementListTest {

    private final UUID tenantId = UUID.randomUUID();
    private final UUID merchantId = UUID.randomUUID();
    private final SettlementBatchRepository batches = mock(SettlementBatchRepository.class);
    private final PayoutAttemptRepository payouts = mock(PayoutAttemptRepository.class);
    private final AuthorizationService authz = mock(AuthorizationService.class);
    private final MerchantScopeService scope = mock(MerchantScopeService.class);

    private SettlementService service() {
        TenantContextResolver resolver = mock(TenantContextResolver.class);
        when(resolver.resolveTenantId()).thenReturn(tenantId);
        return new SettlementService(batches, payouts, null, null, null, null,
            null, null, null, resolver, authz, scope);
    }

    private SettlementBatch batch(String ref, Instant createdAt) {
        Merchant merchant = new Merchant();
        merchant.setId(merchantId);
        SettlementBatch b = new SettlementBatch();
        b.setId(UUID.randomUUID());
        b.setTenantId(tenantId);
        b.setBatchRef(ref);
        b.setMerchant(merchant);
        b.setPeriodStart(LocalDate.of(2026, 12, 1));
        b.setPeriodEnd(LocalDate.of(2026, 12, 7));
        b.setStatus(SettlementStatus.COMPLETED);
        b.setGrossAmountPaise(50000);
        b.setFeeAmountPaise(1000);
        b.setRefundAmountPaise(0);
        b.setNetPayablePaise(49000);
        b.setItemCount(3);
        b.setCreatedAt(createdAt);
        return b;
    }

    @Test
    void operatorListIsTenantScopedWithPayoutStateAndCursor() {
        when(scope.assignedMerchantIds(tenantId)).thenReturn(null); // operator
        // Nanosecond precision: the cursor must not truncate to millis.
        SettlementBatch newer = batch("STL-NEW", Instant.parse("2026-12-10T10:00:00.123456789Z"));
        SettlementBatch older = batch("STL-OLD", Instant.parse("2026-12-09T10:00:00Z"));
        when(batches.findListFirst(eq(tenantId), eq(false), any(), eq(null),
            eq(PageRequest.of(0, 2)))).thenReturn(List.of(newer, older));
        when(payouts.latestPayoutSummary(eq(tenantId),
            eq(List.of(newer.getId(), older.getId()))))
            .thenReturn(List.<Object[]>of(new Object[]{newer.getId(), "FAILED", 2L}));

        CursorPageResponse<SettlementSummaryResponse> page =
            service().listSettlements(null, null, null, 2);

        verify(authz).requirePermission(tenantId, Permissions.SETTLEMENTS_READ);
        assertEquals(2, page.content().size());
        SettlementSummaryResponse first = page.content().get(0);
        assertEquals(newer.getId(), first.id());
        assertEquals("STL-NEW", first.batchRef());
        assertEquals(merchantId, first.merchantId());
        assertEquals("COMPLETED", first.status());
        assertEquals(49000, first.netPayablePaise());
        assertEquals(3, first.itemCount());
        assertEquals("FAILED", first.payoutStatus(), "latest attempt status");
        assertEquals(2, first.payoutAttemptCount());
        SettlementSummaryResponse second = page.content().get(1);
        assertEquals("NONE", second.payoutStatus(), "no attempts yet");
        assertEquals(0, second.payoutAttemptCount());
        assertNotNull(page.nextCursor(), "a full page must offer a next cursor");
        KeysetCursor.Position pos = KeysetCursor.decode(page.nextCursor());
        assertEquals(older.getCreatedAt(), pos.createdAt());
        assertEquals(older.getId(), pos.id());
    }

    @Test
    void cursorContinuesWithMerchantAndStatusFilters() {
        when(scope.assignedMerchantIds(tenantId)).thenReturn(null);
        SettlementBatch seen = batch("STL-SEEN", Instant.parse("2026-12-10T10:00:00Z"));
        SettlementBatch next = batch("STL-NEXT", Instant.parse("2026-12-08T10:00:00Z"));
        String cursor = KeysetCursor.encode(seen.getCreatedAt(), seen.getId());
        when(batches.findListAfter(eq(tenantId), eq(true), eq(Set.of(merchantId)),
            eq(SettlementStatus.COMPLETED), eq(seen.getCreatedAt()), eq(seen.getId()),
            eq(PageRequest.of(0, 20)))).thenReturn(List.of(next));
        when(payouts.latestPayoutSummary(eq(tenantId), eq(List.of(next.getId()))))
            .thenReturn(List.<Object[]>of(new Object[]{next.getId(), "SUCCEEDED", 1L}));

        CursorPageResponse<SettlementSummaryResponse> page = service()
            .listSettlements(merchantId, "COMPLETED", cursor, 20);

        verify(scope).requireMerchantAccess(tenantId, merchantId);
        assertEquals(1, page.content().size());
        assertEquals("SUCCEEDED", page.content().get(0).payoutStatus());
        assertNull(page.nextCursor(), "a partial page is the end of the list");
    }

    @Test
    void merchantViewerWithoutFilterSeesOnlyAssignedMerchants() {
        UUID other = UUID.randomUUID();
        when(scope.assignedMerchantIds(tenantId)).thenReturn(Set.of(merchantId, other));
        when(batches.findListFirst(eq(tenantId), eq(true), eq(Set.of(merchantId, other)),
            eq(null), any())).thenReturn(List.of());

        CursorPageResponse<SettlementSummaryResponse> page =
            service().listSettlements(null, null, null, 20);

        assertEquals(0, page.content().size());
        assertNull(page.nextCursor());
        verify(payouts, never()).latestPayoutSummary(any(), any());
    }

    @Test
    void merchantViewerWithNoAssignmentSeesEmptyPage() {
        when(scope.assignedMerchantIds(tenantId)).thenReturn(Set.of());

        CursorPageResponse<SettlementSummaryResponse> page =
            service().listSettlements(null, null, null, 20);

        assertEquals(0, page.content().size());
        assertNull(page.nextCursor());
        verify(batches, never()).findListFirst(any(), eq(true), any(), any(), any());
    }

    @Test
    void merchantViewerAskingForUnassignedMerchantIs404() {
        UUID unassigned = UUID.randomUUID();
        when(scope.assignedMerchantIds(tenantId)).thenReturn(Set.of(merchantId));
        doThrow(ApiException.notFound("Merchant " + unassigned))
            .when(scope).requireMerchantAccess(tenantId, unassigned);

        ApiException ex = assertThrows(ApiException.class,
            () -> service().listSettlements(unassigned, null, null, 20));

        assertEquals(404, ex.getStatus().value());
        verify(batches, never()).findListFirst(any(), eq(true), any(), any(), any());
    }

    @Test
    void invalidStatusAndCursorAre400() {
        when(scope.assignedMerchantIds(tenantId)).thenReturn(null);
        ApiException badStatus = assertThrows(ApiException.class,
            () -> service().listSettlements(null, "DONE", null, 20));
        assertEquals(400, badStatus.getStatus().value());
        ApiException badCursor = assertThrows(ApiException.class,
            () -> service().listSettlements(null, null, "not-a-cursor!!", 20));
        assertEquals(400, badCursor.getStatus().value());
    }

    @Test
    void sizeIsClampedLikeTheTimeline() {
        when(scope.assignedMerchantIds(tenantId)).thenReturn(null);
        when(batches.findListFirst(eq(tenantId), eq(false), any(), eq(null), any()))
            .thenReturn(List.of());

        assertEquals(100, service().listSettlements(null, null, null, 1_000_000).size());
        verify(batches).findListFirst(eq(tenantId), eq(false), any(), eq(null),
            eq(PageRequest.of(0, 100)));
        assertEquals(1, service().listSettlements(null, null, null, 0).size());
    }
}
