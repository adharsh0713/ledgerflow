package com.ledgerflow.service;

import com.ledgerflow.domain.AuditLog;
import com.ledgerflow.repository.AuditLogRepository;
import com.ledgerflow.repository.MerchantRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.ReconciliationExceptionRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.Permissions;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Audit-log CSV export (Phase 5): tenant-scoped, read-only, capped,
 * and every cell formula-sanitised.
 */
class ReportingServiceAuditExportTest {

    private AuditLog row(String actor, String action, String details) {
        AuditLog a = new AuditLog();
        a.setTenantId(UUID.randomUUID());
        a.setActor(actor);
        a.setActorType("USER");
        a.setAction(action);
        a.setEntityType("Payment");
        a.setEntityId("p-1");
        a.setOutcome("SUCCESS");
        a.setDetails(details);
        a.setCreatedAt(Instant.parse("2026-12-06T10:00:00Z"));
        return a;
    }

    private ReportingService service(AuditLogRepository repo) {
        return new ReportingService(repo, mock(PaymentRepository.class),
            mock(MerchantRepository.class), mock(ReconciliationExceptionRepository.class),
            mock(TenantRepository.class), mock(AuthorizationService.class));
    }

    @Test
    void exportRequiresAuditExportPermission() {
        AuditLogRepository repo = mock(AuditLogRepository.class);
        AuthorizationService authz = mock(AuthorizationService.class);
        ReportingService s = new ReportingService(repo, mock(PaymentRepository.class),
            mock(MerchantRepository.class), mock(ReconciliationExceptionRepository.class),
            mock(TenantRepository.class), authz);
        when(repo.findByTenantIdOrderByCreatedAtDesc(any(), any()))
            .thenReturn(Page.empty());
        UUID tenant = UUID.randomUUID();
        s.exportAuditCsv(tenant, null);
        verify(authz).requirePermission(tenant, Permissions.AUDIT_EXPORT);
    }

    @Test
    void formulaValuesInAuditDetailsAreNeutralised() {
        AuditLogRepository repo = mock(AuditLogRepository.class);
        AuditLog evil = row("@operator", "LOGIN_FAILED", "=cmd|'/C calc'!A0");
        AuditLog plus = row("operator", "NOTE", "+2+2=4");
        when(repo.findByTenantIdOrderByCreatedAtDesc(any(), any()))
            .thenReturn(new PageImpl<>(List.of(evil, plus)));
        String csv = service(repo).exportAuditCsv(UUID.randomUUID(), null);
        String[] lines = csv.split("\n");
        assertEquals("created_at,actor,actor_type,action,entity_type,entity_id,outcome,reason_code,details",
            lines[0]);
        // No line may start a cell with a live formula.
        for (String line : lines) {
            assertTrue(!line.contains(",=cmd"), "formula must be neutralised: " + line);
        }
        assertTrue(lines[1].contains("'@operator"), "actor @-prefix must be quoted: " + lines[1]);
        assertTrue(lines[1].contains("'=cmd|'/C calc'!A0"), "details formula must be quoted: " + lines[1]);
        assertTrue(lines[2].contains("'+2+2=4"), "details +-prefix must be quoted: " + lines[2]);
    }

    @Test
    void exportIsCappedAtOneThousandRows() {
        AuditLogRepository repo = mock(AuditLogRepository.class);
        when(repo.findByTenantIdOrderByCreatedAtDesc(any(), any()))
            .thenReturn(Page.empty());
        service(repo).exportAuditCsv(UUID.randomUUID(), null);
        org.mockito.ArgumentCaptor<Pageable> page =
            org.mockito.ArgumentCaptor.forClass(Pageable.class);
        verify(repo).findByTenantIdOrderByCreatedAtDesc(any(), page.capture());
        assertEquals(1000, page.getValue().getPageSize());
        assertEquals(ReportingService.MAX_AUDIT_EXPORT_ROWS, 1000);
    }

    @Test
    void actionFilterIsPassedThrough() {
        AuditLogRepository repo = mock(AuditLogRepository.class);
        when(repo.findByTenantIdAndActionOrderByCreatedAtDesc(any(), eq("LOGIN_FAILED"), any()))
            .thenReturn(Page.empty());
        UUID tenant = UUID.randomUUID();
        service(repo).exportAuditCsv(tenant, "LOGIN_FAILED");
        verify(repo).findByTenantIdAndActionOrderByCreatedAtDesc(eq(tenant),
            eq("LOGIN_FAILED"), any());
    }
}
