package com.ledgerflow.service;

import com.ledgerflow.domain.ExceptionStatus;
import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.dto.AuthDtos.AuditEventView;
import com.ledgerflow.dto.AuthDtos.ReportSummaryView;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.repository.AuditLogRepository;
import com.ledgerflow.repository.MerchantRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.ReconciliationExceptionRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.CsvSanitizer;
import com.ledgerflow.security.Permissions;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Tenant audit reads, tenant report summaries and platform health
 * (SAAS §6.3/§6.9/§6.13/§12). All figures are computed server-side from
 * authoritative data — the console no longer sums a 100-row page.
 * Platform audit shows identity/lifecycle events only, never financial
 * records.
 */
@Service
public class ReportingService {

    /** Identity / lifecycle actions a platform operator may see (SAAS §6.13). */
    public static final List<String> PLATFORM_AUDIT_ACTIONS = List.of(
        "TENANT_CREATED", "TENANT_UPDATED", "TENANT_STATUS_CHANGED",
        "MEMBER_INVITED", "INVITATION_ACCEPTED", "INVITATION_RESENT",
        "MEMBER_ROLE_CHANGED", "MEMBER_STATUS_CHANGED",
        "MERCHANT_ACCESS_GRANTED", "MERCHANT_ACCESS_REVOKED",
        "PASSWORD_RESET_REQUESTED", "PASSWORD_RESET",
        "SESSION_REVOKED", "API_CREDENTIAL_CREATED", "API_CREDENTIAL_REVOKED",
        "LOGIN_FAILED", "ACCESS_DENIED");

    private final AuditLogRepository auditLogRepository;
    private final PaymentRepository paymentRepository;
    private final MerchantRepository merchantRepository;
    private final ReconciliationExceptionRepository exceptionRepository;
    private final TenantRepository tenantRepository;
    private final AuthorizationService authz;

    public ReportingService(AuditLogRepository auditLogRepository,
                            PaymentRepository paymentRepository,
                            MerchantRepository merchantRepository,
                            ReconciliationExceptionRepository exceptionRepository,
                            TenantRepository tenantRepository,
                            AuthorizationService authz) {
        this.auditLogRepository = auditLogRepository;
        this.paymentRepository = paymentRepository;
        this.merchantRepository = merchantRepository;
        this.exceptionRepository = exceptionRepository;
        this.tenantRepository = tenantRepository;
        this.authz = authz;
    }

    @Transactional(readOnly = true)
    public PageResponse<AuditEventView> auditEvents(UUID tenantId, String action, Pageable pageable) {
        authz.requirePermission(tenantId, Permissions.AUDIT_READ);
        Page<com.ledgerflow.domain.AuditLog> page = action == null
            ? auditLogRepository.findByTenantIdOrderByCreatedAtDesc(tenantId, pageable)
            : auditLogRepository.findByTenantIdAndActionOrderByCreatedAtDesc(tenantId, action, pageable);
        return new PageResponse<>(page.map(a -> new AuditEventView(a.getId(), a.getTenantId(),
            a.getActor(), a.getActorUserId(), a.getActorType(), a.getAction(), a.getEntityType(),
            a.getEntityId(), a.getOutcome(), a.getReasonCode(), a.getDetails(),
            a.getCreatedAt())).getContent(),
            page.getNumber(), page.getSize(), page.getTotalElements(), page.getTotalPages());
    }

    /**
     * Audit-log CSV export (Phase 5). The {@code AUDIT_EXPORT} permission
     * existed in the matrix with no endpoint behind it; this is that
     * endpoint, tenant-scoped and read-only like the JSON read path.
     * Capped at {@value #MAX_AUDIT_EXPORT_ROWS} rows (newest first) so
     * an export can never stream the whole table. Every cell goes
     * through {@link CsvSanitizer}: audit details carry operator- and
     * user-supplied text (identifiers, filenames, notes), and a value
     * starting with {@code =}, {@code +}, {@code -} or {@code @} would
     * otherwise become a live formula when the CSV is opened in a
     * spreadsheet (formula injection). The stored audit rows are never
     * modified by an export.
     */
    public static final int MAX_AUDIT_EXPORT_ROWS = 1000;

    @Transactional(readOnly = true)
    public String exportAuditCsv(UUID tenantId, String action) {
        authz.requirePermission(tenantId, Permissions.AUDIT_EXPORT);
        Pageable page = PageRequest.of(0, MAX_AUDIT_EXPORT_ROWS);
        Page<com.ledgerflow.domain.AuditLog> rows = action == null
            ? auditLogRepository.findByTenantIdOrderByCreatedAtDesc(tenantId, page)
            : auditLogRepository.findByTenantIdAndActionOrderByCreatedAtDesc(tenantId, action, page);
        StringBuilder out = new StringBuilder();
        out.append(CsvSanitizer.toCsvRow("created_at", "actor", "actor_type", "action",
            "entity_type", "entity_id", "outcome", "reason_code", "details")).append('\n');
        for (com.ledgerflow.domain.AuditLog a : rows) {
            out.append(CsvSanitizer.toCsvRow(
                a.getCreatedAt() == null ? "" : a.getCreatedAt().toString(),
                a.getActor(), a.getActorType(), a.getAction(), a.getEntityType(),
                a.getEntityId(), a.getOutcome(), a.getReasonCode(), a.getDetails()))
                .append('\n');
        }
        return out.toString();
    }

    @Transactional(readOnly = true)
    public ReportSummaryView reportSummary(UUID tenantId) {
        authz.requirePermission(tenantId, Permissions.REPORTS_READ);
        List<Payment> settled = paymentRepository.findByTenantIdAndStatusIn(tenantId,
            List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED,
                PaymentStatus.REFUNDED));
        long capturedGross = settled.stream().mapToLong(Payment::getCapturedPaise).sum();
        long fees = settled.stream().mapToLong(Payment::getFeePaise).sum();
        long payable = settled.stream().mapToLong(Payment::netPayablePaise).sum();
        long settledCount = settled.stream()
            .filter(p -> p.getSettlementBatch() != null).count();
        long settledPaise = settled.stream()
            .filter(p -> p.getSettlementBatch() != null)
            .mapToLong(Payment::netPayablePaise).sum();
        long openExceptions = exceptionRepository.countByTenantIdAndStatus(
            tenantId, ExceptionStatus.OPEN);
        return new ReportSummaryView(tenantId, capturedGross, fees, payable, openExceptions,
            settled.size(), merchantRepository.countByTenantId(tenantId),
            settledPaise, "INR", Instant.now());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> platformHealth() {
        Map<String, Object> health = new HashMap<>();
        health.put("status", "UP");
        health.put("tenants", tenantRepository.count());
        health.put("tenantsByStatus", tenantRepository.findAll().stream()
            .collect(java.util.stream.Collectors.groupingBy(
                t -> t.getStatus(), java.util.stream.Collectors.counting())));
        health.put("generatedAt", Instant.now().toString());
        return health;
    }

    @Transactional(readOnly = true)
    public PageResponse<AuditEventView> platformAudit(Pageable pageable) {
        Page<com.ledgerflow.domain.AuditLog> page = auditLogRepository
            .findByActionInOrderByCreatedAtDesc(PLATFORM_AUDIT_ACTIONS, pageable);
        return new PageResponse<>(page.map(a -> new AuditEventView(a.getId(), a.getTenantId(),
            a.getActor(), a.getActorUserId(), a.getActorType(), a.getAction(), a.getEntityType(),
            a.getEntityId(), a.getOutcome(), a.getReasonCode(), a.getDetails(),
            a.getCreatedAt())).getContent(),
            page.getNumber(), page.getSize(), page.getTotalElements(), page.getTotalPages());
    }
}
