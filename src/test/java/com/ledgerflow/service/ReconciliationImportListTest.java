package com.ledgerflow.service;

import com.ledgerflow.domain.StatementImport;
import com.ledgerflow.dto.Dtos.CursorPageResponse;
import com.ledgerflow.dto.Dtos.ReconciliationImportResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.StatementImportRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextResolver;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * GET /api/v1/reconciliation/imports — newest-first
 * keyset list. Authorization matches the import detail read:
 * reconciliation.read, which merchant viewers do not hold (imports
 * are tenant-level, with no merchant scope to narrow to).
 */
class ReconciliationImportListTest {

    private final UUID tenantId = UUID.randomUUID();
    private final StatementImportRepository imports = mock(StatementImportRepository.class);
    private final AuthorizationService authz = mock(AuthorizationService.class);

    private ReconciliationService service() {
        TenantContextResolver resolver = mock(TenantContextResolver.class);
        when(resolver.resolveTenantId()).thenReturn(tenantId);
        return new ReconciliationService(imports, null, null, null, null, null, 2,
            resolver, authz, mock(MerchantScopeService.class), null, null, null, null);
    }

    private StatementImport importRecord(String fileName, String status, Instant createdAt) {
        StatementImport i = new StatementImport();
        i.setId(UUID.randomUUID());
        i.setTenantId(tenantId);
        i.setFileName(fileName);
        i.setFileHash("hash-" + fileName);
        i.setStatus(status);
        i.setTotalRows(10);
        i.setProcessedRows(10);
        i.setMatchedCount(8);
        i.setExceptionCount(2);
        i.setCreatedAt(createdAt);
        return i;
    }

    @Test
    void listIsTenantScopedNewestFirstWithCursor() {
        StatementImport newer = importRecord("new.csv", "COMPLETED",
            Instant.parse("2026-12-10T10:00:00.123456789Z"));
        StatementImport older = importRecord("old.csv", "FAILED",
            Instant.parse("2026-12-09T10:00:00Z"));
        when(imports.findListFirst(eq(tenantId), eq(null), eq(PageRequest.of(0, 2))))
            .thenReturn(List.of(newer, older));

        CursorPageResponse<ReconciliationImportResponse> page =
            service().listImports(null, null, 2);

        verify(authz).requirePermission(tenantId, Permissions.RECONCILIATION_READ);
        assertEquals(2, page.content().size());
        assertEquals(newer.getId(), page.content().get(0).id());
        assertEquals("COMPLETED", page.content().get(0).status());
        assertFalse(page.content().get(0).replayed(), "list rows are never replays");
        assertNotNull(page.nextCursor());
        KeysetCursor.Position pos = KeysetCursor.decode(page.nextCursor());
        assertEquals(older.getCreatedAt(), pos.createdAt());
        assertEquals(older.getId(), pos.id());
    }

    @Test
    void cursorContinuesWithStatusFilter() {
        StatementImport seen = importRecord("seen.csv", "COMPLETED",
            Instant.parse("2026-12-10T10:00:00Z"));
        StatementImport next = importRecord("next.csv", "COMPLETED",
            Instant.parse("2026-12-08T10:00:00Z"));
        String cursor = KeysetCursor.encode(seen.getCreatedAt(), seen.getId());
        when(imports.findListAfter(eq(tenantId), eq("COMPLETED"),
            eq(seen.getCreatedAt()), eq(seen.getId()), eq(PageRequest.of(0, 20))))
            .thenReturn(List.of(next));

        CursorPageResponse<ReconciliationImportResponse> page =
            service().listImports("COMPLETED", cursor, 20);

        assertEquals(1, page.content().size());
        assertNull(page.nextCursor(), "a partial page is the end of the list");
    }

    @Test
    void merchantViewerIsDeniedExactlyLikeTheDetailRead() {
        // The permission matrix is the reason: merchant viewers hold
        // no reconciliation.read, operators and auditors do.
        assertFalse(Permissions.roleHas("MERCHANT_VIEWER", Permissions.RECONCILIATION_READ));
        assertTrue(Permissions.roleHas("OPERATIONS_MANAGER", Permissions.RECONCILIATION_READ));
        assertTrue(Permissions.roleHas("AUDITOR", Permissions.RECONCILIATION_READ));
        doThrow(new ApiException(HttpStatus.FORBIDDEN,
                "Forbidden: this role may not perform this operation"))
            .when(authz).requirePermission(tenantId, Permissions.RECONCILIATION_READ);

        ApiException ex = assertThrows(ApiException.class,
            () -> service().listImports(null, null, 20));

        assertEquals(403, ex.getStatus().value());
        verify(imports, never()).findListFirst(any(), any(), any());
    }

    @Test
    void invalidStatusAndCursorAre400() {
        ApiException badStatus = assertThrows(ApiException.class,
            () -> service().listImports("IMPORTED", null, 20));
        assertEquals(400, badStatus.getStatus().value(),
            "the pre-V7 IMPORTED label is not a filterable status");
        ApiException badCursor = assertThrows(ApiException.class,
            () -> service().listImports(null, "not-a-cursor!!", 20));
        assertEquals(400, badCursor.getStatus().value());
    }

    @Test
    void sizeIsClampedLikeTheTimeline() {
        when(imports.findListFirst(eq(tenantId), eq(null), any())).thenReturn(List.of());

        assertEquals(100, service().listImports(null, null, 1_000_000).size());
        verify(imports).findListFirst(eq(tenantId), eq(null), eq(PageRequest.of(0, 100)));
        assertEquals(1, service().listImports(null, null, 0).size());
    }
}
