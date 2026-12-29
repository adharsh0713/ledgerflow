package com.ledgerflow.service;

import com.ledgerflow.dto.Dtos.OverviewAggregatesResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.JournalEntryRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.ReconciliationExceptionRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.repository.StatementImportRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextResolver;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * GET /api/v1/overview/aggregates — scope
 * resolution and field mapping. The aggregate SQL semantics
 * themselves (ready-to-settle exclusion, ledger balance, exception
 * scoping) are covered against real PostgreSQL by
 * TenantIsolationIntegrationTest (authored, needs Docker); these
 * unit tests prove which scope each query is called with and that
 * no figure is widened beyond the caller's merchants.
 */
class OverviewAggregatesTest {

    private static final Instant AS_OF = Instant.parse("2026-12-13T12:00:00Z");

    private final UUID tenantId = UUID.randomUUID();
    private final UUID merchantId = UUID.randomUUID();
    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final JournalEntryRepository journal = mock(JournalEntryRepository.class);
    private final SettlementBatchRepository settlements = mock(SettlementBatchRepository.class);
    private final ReconciliationExceptionRepository exceptions =
        mock(ReconciliationExceptionRepository.class);
    private final StatementImportRepository imports = mock(StatementImportRepository.class);
    private final AuthorizationService authz = mock(AuthorizationService.class);
    private final MerchantScopeService scope = mock(MerchantScopeService.class);

    private OverviewService service() {
        TenantContextResolver resolver = mock(TenantContextResolver.class);
        when(resolver.resolveTenantId()).thenReturn(tenantId);
        return new OverviewService(payments, journal, settlements, exceptions, imports,
            resolver, authz, scope, Clock.fixed(AS_OF, ZoneOffset.UTC));
    }

    /** Distinct value per column so a mapping swap cannot pass. */
    private void stubAggregates() {
        when(payments.aggregateCounts(eq(tenantId), anyInt(), any()))
            .thenReturn(List.<Object[]>of(new Object[]{
                11L, 2L, 1L, 4L, 2L, 1L, 1L, 5L, 123456L}));
        when(settlements.aggregateCounts(eq(tenantId), anyBoolean(), any()))
            .thenReturn(List.<Object[]>of(new Object[]{3L, 98765L}));
        when(exceptions.countOpenScoped(eq(tenantId), anyBoolean(), any()))
            .thenReturn(7L);
    }

    private void assertMapped(OverviewAggregatesResponse r) {
        assertEquals(AS_OF, r.asOf());
        assertEquals("INR", r.currency());
        assertEquals(11, r.totalPayments());
        assertEquals(2, r.createdCount());
        assertEquals(1, r.authorizedCount());
        assertEquals(4, r.capturedCount());
        assertEquals(2, r.partiallyRefundedCount());
        assertEquals(1, r.refundedCount());
        assertEquals(1, r.voidedCount());
        assertEquals(5, r.readyToSettleCount());
        assertEquals(123456, r.readyToSettleNetPayablePaise());
        assertEquals(7, r.openExceptions());
        assertEquals(3, r.settlementsCount());
        assertEquals(98765, r.settlementsCompletedNetPaise());
    }

    @Test
    void operatorWithoutMerchantSeesWholeTenant() {
        when(scope.assignedMerchantIds(tenantId)).thenReturn(null);
        stubAggregates();
        when(journal.merchantPayableBalanceScoped(eq(tenantId), eq(0), any()))
            .thenReturn(555000L);
        when(imports.countByTenantId(tenantId)).thenReturn(9L);

        OverviewAggregatesResponse r = service().aggregates(null);

        verify(authz).requirePermission(tenantId, Permissions.REPORTS_READ);
        verify(payments).aggregateCounts(eq(tenantId), eq(0), any());
        verify(settlements).aggregateCounts(eq(tenantId), eq(false), any());
        verify(exceptions).countOpenScoped(eq(tenantId), eq(false), any());
        verify(journal, never()).merchantPayableBalance(any(), any());
        assertNull(r.merchantId());
        assertEquals(555000, r.merchantPayableBalancePaise());
        assertEquals(9, r.importsCount());
        assertMapped(r);
    }

    @Test
    void operatorWithMerchantNarrowsEveryMerchantFigure() {
        when(scope.assignedMerchantIds(tenantId)).thenReturn(null);
        stubAggregates();
        when(journal.merchantPayableBalance(tenantId, merchantId)).thenReturn(49000L);
        when(imports.countByTenantId(tenantId)).thenReturn(9L);

        OverviewAggregatesResponse r = service().aggregates(merchantId);

        verify(scope).requireMerchantAccess(tenantId, merchantId);
        verify(payments).aggregateCounts(tenantId, 1, Set.of(merchantId));
        verify(settlements).aggregateCounts(tenantId, true, Set.of(merchantId));
        verify(exceptions).countOpenScoped(tenantId, true, Set.of(merchantId));
        // Single-merchant balance reuses the merchant-ledger aggregate.
        verify(journal).merchantPayableBalance(tenantId, merchantId);
        verify(journal, never()).merchantPayableBalanceScoped(any(), anyInt(), any());
        assertEquals(merchantId, r.merchantId());
        assertEquals(49000, r.merchantPayableBalancePaise());
        // Imports carry no merchant: the count stays tenant-wide for
        // an unscoped caller (documented in docs/API.md).
        assertEquals(9, r.importsCount());
        assertMapped(r);
    }

    @Test
    void merchantViewerWithoutFilterIsScopedToAssignedMerchants() {
        UUID other = UUID.randomUUID();
        when(scope.assignedMerchantIds(tenantId)).thenReturn(Set.of(merchantId, other));
        stubAggregates();
        when(journal.merchantPayableBalanceScoped(
            tenantId, 1, Set.of(merchantId, other))).thenReturn(777000L);

        OverviewAggregatesResponse r = service().aggregates(null);

        verify(payments).aggregateCounts(tenantId, 1, Set.of(merchantId, other));
        verify(settlements).aggregateCounts(tenantId, true, Set.of(merchantId, other));
        verify(exceptions).countOpenScoped(tenantId, true, Set.of(merchantId, other));
        assertNull(r.merchantId());
        assertEquals(777000, r.merchantPayableBalancePaise());
        // No reconciliation.read: tenant import activity is not
        // disclosed to a merchant-scoped caller.
        assertEquals(0, r.importsCount());
        verify(imports, never()).countByTenantId(any());
        assertMapped(r);
    }

    @Test
    void merchantViewerWithOwnMerchantAndUnassignedMerchant() {
        when(scope.assignedMerchantIds(tenantId)).thenReturn(Set.of(merchantId));
        stubAggregates();
        when(journal.merchantPayableBalance(tenantId, merchantId)).thenReturn(49000L);

        OverviewAggregatesResponse r = service().aggregates(merchantId);
        assertEquals(merchantId, r.merchantId());
        assertEquals(0, r.importsCount());
        verify(imports, never()).countByTenantId(any());

        UUID unassigned = UUID.randomUUID();
        doThrow(ApiException.notFound("Merchant " + unassigned))
            .when(scope).requireMerchantAccess(tenantId, unassigned);
        ApiException ex = assertThrows(ApiException.class,
            () -> service().aggregates(unassigned));
        assertEquals(404, ex.getStatus().value());
    }

    @Test
    void merchantViewerWithNoAssignmentGetsZerosWithoutQueries() {
        when(scope.assignedMerchantIds(tenantId)).thenReturn(Set.of());

        OverviewAggregatesResponse r = service().aggregates(null);

        assertEquals(AS_OF, r.asOf());
        assertNull(r.merchantId());
        assertEquals(0, r.totalPayments());
        assertEquals(0, r.readyToSettleNetPayablePaise());
        assertEquals(0, r.merchantPayableBalancePaise());
        assertEquals(0, r.openExceptions());
        assertEquals(0, r.settlementsCompletedNetPaise());
        assertEquals(0, r.importsCount());
        verify(payments, never()).aggregateCounts(any(), anyInt(), any());
        verify(journal, never()).merchantPayableBalanceScoped(any(), anyInt(), any());
        verify(imports, never()).countByTenantId(any());
    }

    @Test
    void emptyTenantReturnsZeros() {
        when(scope.assignedMerchantIds(tenantId)).thenReturn(null);
        when(payments.aggregateCounts(eq(tenantId), eq(0), any()))
            .thenReturn(List.<Object[]>of(new Object[]{0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L}));
        when(settlements.aggregateCounts(eq(tenantId), eq(false), any()))
            .thenReturn(List.<Object[]>of(new Object[]{0L, 0L}));
        when(exceptions.countOpenScoped(eq(tenantId), eq(false), any())).thenReturn(0L);
        when(journal.merchantPayableBalanceScoped(eq(tenantId), eq(0), any()))
            .thenReturn(0L);
        when(imports.countByTenantId(tenantId)).thenReturn(0L);

        OverviewAggregatesResponse r = service().aggregates(null);

        assertEquals(0, r.totalPayments());
        assertEquals(0, r.authorizedCount());
        assertEquals(0, r.capturedCount());
        assertEquals(0, r.readyToSettleCount());
        assertEquals(0, r.merchantPayableBalancePaise());
        assertEquals(0, r.settlementsCount());
        assertEquals(0, r.importsCount());
    }
}
