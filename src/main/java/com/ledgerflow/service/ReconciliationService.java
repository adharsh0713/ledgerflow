package com.ledgerflow.service;

import com.ledgerflow.domain.ExceptionSeverity;
import com.ledgerflow.domain.ExceptionType;
import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.domain.ReconciliationException;
import com.ledgerflow.domain.ReconciliationMatch;
import com.ledgerflow.domain.StatementImport;
import com.ledgerflow.domain.StatementLine;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.dto.Dtos.ReconciliationExceptionResponse;
import com.ledgerflow.dto.Dtos.ReconciliationImportResponse;
import com.ledgerflow.dto.Dtos.ResolveExceptionRequest;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.ReconciliationExceptionRepository;
import com.ledgerflow.repository.ReconciliationMatchRepository;
import com.ledgerflow.repository.StatementImportRepository;
import com.ledgerflow.repository.StatementLineRepository;
import com.ledgerflow.repository.TenantEntitlementRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextResolver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CSV statement import + deterministic reconciliation.
 * Import rules: the whole file is validated first - any malformed row rejects
 * the entire import with actionable errors and nothing is persisted.
 * Re-import of the same file (same SHA-256) returns the original import.
 */
@Service
public class ReconciliationService {

    public static final String[] EXPECTED_HEADER =
        {"statement_ref", "payment_ref", "amount_paise", "currency", "value_date"};

    private final StatementImportRepository importRepository;
    private final StatementLineRepository lineRepository;
    private final ReconciliationMatchRepository matchRepository;
    private final ReconciliationExceptionRepository exceptionRepository;
    private final PaymentRepository paymentRepository;
    private final AuditService auditService;
    private final int dateToleranceDays;
    private final TenantContextResolver resolver;
    private final AuthorizationService authz;
    private final MerchantScopeService scope;
    private final TenantEntitlementRepository entitlementRepository;
    private final OutboxService outboxService;

    public ReconciliationService(StatementImportRepository importRepository,
                                 StatementLineRepository lineRepository,
                                 ReconciliationMatchRepository matchRepository,
                                 ReconciliationExceptionRepository exceptionRepository,
                                 PaymentRepository paymentRepository,
                                 AuditService auditService,
                                 @Value("${ledgerflow.reconciliation.date-tolerance-days:2}") int dateToleranceDays,
                                 TenantContextResolver resolver,
                                 AuthorizationService authz,
                                 MerchantScopeService scope,
                                 TenantEntitlementRepository entitlementRepository,
                                 OutboxService outboxService) {
        this.importRepository = importRepository;
        this.lineRepository = lineRepository;
        this.matchRepository = matchRepository;
        this.exceptionRepository = exceptionRepository;
        this.paymentRepository = paymentRepository;
        this.auditService = auditService;
        this.dateToleranceDays = dateToleranceDays;
        this.resolver = resolver;
        this.authz = authz;
        this.scope = scope;
        this.entitlementRepository = entitlementRepository;
        this.outboxService = outboxService;
    }

    private UUID tenantId() {
        return resolver.resolveTenantId();
    }

    /** Parsed, validated CSV row. */
    public record ParsedRow(String statementRef, String paymentRef, long amountPaise,
                            String currency, LocalDate valueDate, int lineNumber) {}

    /** Validates the whole file before anything is persisted. */
    public List<ParsedRow> parseAndValidate(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        String[] lines = text.split("\\r?\\n");
        List<String> errors = new ArrayList<>();
        if (lines.length == 0 || lines[0].isBlank()) {
            throw ApiException.badRequest("Statement file is empty");
        }
        String[] header = split(lines[0]);
        if (header.length != EXPECTED_HEADER.length) {
            throw ApiException.badRequest("Invalid header: expected "
                + String.join(",", EXPECTED_HEADER) + " but got " + lines[0].trim());
        }
        for (int i = 0; i < EXPECTED_HEADER.length; i++) {
            if (!EXPECTED_HEADER[i].equals(header[i].trim().toLowerCase())) {
                throw ApiException.badRequest("Invalid header column " + (i + 1)
                    + ": expected '" + EXPECTED_HEADER[i] + "' but got '" + header[i].trim() + "'");
            }
        }
        List<ParsedRow> rows = new ArrayList<>();
        Set<String> seenRefs = new HashSet<>();
        for (int i = 1; i < lines.length; i++) {
            String raw = lines[i];
            if (raw.isBlank()) continue; // tolerate a trailing blank line
            int lineNo = i + 1;
            String[] cols = split(raw);
            if (cols.length != EXPECTED_HEADER.length) {
                errors.add("line " + lineNo + ": expected 5 columns, found " + cols.length);
                continue;
            }
            String statementRef = cols[0].trim();
            String paymentRef = cols[1].trim();
            String amountRaw = cols[2].trim();
            String currency = cols[3].trim();
            String dateRaw = cols[4].trim();
            if (statementRef.isEmpty()) errors.add("line " + lineNo + ": statement_ref is empty");
            if (paymentRef.isEmpty()) errors.add("line " + lineNo + ": payment_ref is empty");
            if (!seenRefs.add(statementRef)) {
                errors.add("line " + lineNo + ": duplicate statement_ref '" + statementRef + "' in this file");
            }
            long amount = 0;
            try {
                amount = Long.parseLong(amountRaw);
                if (amount < 0) errors.add("line " + lineNo + ": amount_paise must be >= 0, got " + amountRaw);
            } catch (NumberFormatException e) {
                errors.add("line " + lineNo + ": amount_paise '" + amountRaw + "' is not an integer number of paise");
            }
            if (!"INR".equalsIgnoreCase(currency)) {
                errors.add("line " + lineNo + ": currency must be INR, got '" + currency + "'");
            }
            LocalDate valueDate = null;
            try {
                valueDate = LocalDate.parse(dateRaw);
            } catch (DateTimeParseException e) {
                errors.add("line " + lineNo + ": value_date '" + dateRaw + "' is not yyyy-MM-dd");
            }
            if (errors.stream().noneMatch(e -> e.startsWith("line " + lineNo + ":"))) {
                rows.add(new ParsedRow(statementRef, paymentRef, amount, currency.toUpperCase(), valueDate, lineNo));
            }
        }
        if (!errors.isEmpty()) {
            throw ApiException.badRequest("Statement rejected: " + String.join("; ", errors));
        }
        if (rows.isEmpty()) {
            throw ApiException.badRequest("Statement contains no data rows");
        }
        return rows;
    }

    private String[] split(String line) {
        return line.split(",", -1);
    }

    @Transactional
    public ReconciliationImportResponse importStatement(byte[] bytes, String fileName, String actor) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.RECONCILIATION_IMPORT);
        String fileHash = IdempotencyService.sha256Hex(bytes);
        var existing = importRepository.findByTenantIdAndFileHash(tenantId, fileHash);
        if (existing.isPresent()) {
            // Reimport is safe: return the original import, no new rows/effects.
            return toResponse(existing.get(), true);
        }
        List<ParsedRow> rows = parseAndValidate(bytes);
        var entitlement = entitlementRepository.findByTenantId(tenantId).orElse(null);
        if (entitlement != null && entitlement.getMaxImportRows() != null
                && rows.size() > entitlement.getMaxImportRows()) {
            throw ApiException.badRequest("Statement exceeds the tenant import limit of "
                + entitlement.getMaxImportRows() + " rows");
        }

        StatementImport importRecord = new StatementImport();
        importRecord.setTenantId(tenantId);
        importRecord.setFileName(fileName);
        importRecord.setFileHash(fileHash);
        importRecord.setImportedBy(actor);
        importRecord = importRepository.save(importRecord);

        Set<String> importedRefs = new HashSet<>();
        Set<UUID> matchedPaymentIds = new HashSet<>();
        int matched = 0, exceptions = 0;

        for (ParsedRow row : rows) {
            importedRefs.add(row.paymentRef());
            StatementLine line = new StatementLine();
            line.setTenantId(tenantId);
            line.setStatementImport(importRecord);
            line.setStatementRef(row.statementRef());
            line.setPaymentRef(row.paymentRef());
            line.setAmountPaise(row.amountPaise());
            line.setCurrency(row.currency());
            line.setValueDate(row.valueDate());

            List<Payment> candidates = paymentRepository.findByTenantIdAndMerchantReferenceAndStatusIn(
                tenantId, row.paymentRef(), List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED, PaymentStatus.REFUNDED));
            StatementMatcher.Decision decision = StatementMatcher.match(
                candidates, row.amountPaise(), row.valueDate(), dateToleranceDays);

            // One payment must not be matched by two different statement rows.
            if (decision.outcome() == StatementMatcher.Outcome.MATCHED
                    && decision.payment() != null
                    && !matchedPaymentIds.add(decision.payment().getId())) {
                decision = new StatementMatcher.Decision(StatementMatcher.Outcome.AMBIGUOUS, null,
                    "Payment already matched by an earlier statement row in this file");
            }

            line.setStatus(StatementMatcher.toStatus(decision.outcome()));
            line.setNote(decision.note());
            if (decision.payment() != null && decision.outcome() == StatementMatcher.Outcome.MATCHED) {
                line.setMatchedPaymentId(decision.payment().getId());
            }
            line = lineRepository.save(line);

            if (decision.outcome() == StatementMatcher.Outcome.MATCHED) {
                matched++;
                ReconciliationMatch match = new ReconciliationMatch();
                match.setTenantId(tenantId);
                match.setStatementLine(line);
                match.setPayment(decision.payment());
                matchRepository.save(match);
            } else {
                exceptions++;
                createException(decision, line);
            }
            importRecord.getLines().add(line);
        }

        // Unmatched internal payments: captured but absent from this statement.
        // Tenant-scoped: only this tenant's captured payments can appear here.
        List<Payment> allCaptured = paymentRepository.findByTenantIdAndStatusIn(tenantId,
                List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED)).stream()
            .filter(p -> p.getStatus() == PaymentStatus.CAPTURED
                || p.getStatus() == PaymentStatus.PARTIALLY_REFUNDED)
            .toList();
        for (Payment payment : allCaptured) {
            if (!importedRefs.contains(payment.getMerchantReference())) {
                ReconciliationException ex = new ReconciliationException();
                ex.setTenantId(tenantId);
                ex.setType(ExceptionType.UNMATCHED_INTERNAL);
                ex.setSeverity(ExceptionSeverity.LOW);
                ex.setPayment(payment);
                ex.setDescription("Internal payment " + payment.getMerchantReference()
                    + " (" + payment.getCapturedPaise() + " paise) has no statement row in this import");
                exceptionRepository.save(ex);
                exceptions++;
            }
        }

        importRecord.setTotalRows(rows.size());
        importRecord.setMatchedCount(matched);
        importRecord.setExceptionCount(exceptions);
        importRecord = importRepository.save(importRecord);
        outboxService.write("STATEMENT_IMPORTED", "StatementImport", importRecord.getId().toString(), Map.of(
            "statementImportId", importRecord.getId().toString(),
            "fileHash", fileHash,
            "totalRows", rows.size(),
            "matchedCount", matched,
            "exceptionCount", exceptions));
        auditService.log("STATEMENT_IMPORTED", "StatementImport", importRecord.getId().toString(),
            "Imported " + fileName + ": " + matched + " matched, " + exceptions + " exceptions");
        return toResponse(importRecord, false);
    }

    private void createException(StatementMatcher.Decision decision, StatementLine line) {
        ReconciliationException ex = new ReconciliationException();
        ex.setTenantId(line.getTenantId());
        ex.setStatementLine(line);
        ex.setPayment(decision.payment());
        ex.setDescription(decision.note());
        switch (decision.outcome()) {
            case AMOUNT_MISMATCH -> {
                ex.setType(ExceptionType.AMOUNT_MISMATCH);
                ex.setSeverity(ExceptionSeverity.HIGH);
            }
            case DATE_MISMATCH -> {
                ex.setType(ExceptionType.DATE_MISMATCH);
                ex.setSeverity(ExceptionSeverity.LOW);
            }
            case UNMATCHED_EXTERNAL -> {
                ex.setType(ExceptionType.UNMATCHED_EXTERNAL);
                ex.setSeverity(ExceptionSeverity.MEDIUM);
            }
            case AMBIGUOUS -> {
                ex.setType(ExceptionType.AMBIGUOUS_MATCH);
                ex.setSeverity(ExceptionSeverity.HIGH);
            }
            default -> {
                ex.setType(ExceptionType.AMOUNT_MISMATCH);
                ex.setSeverity(ExceptionSeverity.MEDIUM);
            }
        }
        exceptionRepository.save(ex);
    }

    @Transactional(readOnly = true)
    public ReconciliationImportResponse getImport(UUID id) {
        UUID tenantId = tenantId();
        authz.requirePermission(tenantId, Permissions.RECONCILIATION_READ);
        StatementImport importRecord = importRepository.findByTenantIdAndId(tenantId, id)
            .orElseThrow(() -> ApiException.notFound("Statement import " + id));
        return toResponse(importRecord, false);
    }

    @Transactional(readOnly = true)
    public PageResponse<ReconciliationExceptionResponse> listExceptions(
            com.ledgerflow.domain.ExceptionStatus status, Pageable pageable) {
        UUID tenantId = tenantId();
        // Merchant viewers have no exception access at all (SAAS §5.3).
        authz.requirePermission(tenantId, Permissions.EXCEPTIONS_READ);
        Page<ReconciliationException> page = status == null
            ? exceptionRepository.findByTenantId(tenantId, pageable)
            : exceptionRepository.findByTenantIdAndStatus(tenantId, status, pageable);
        return new PageResponse<>(page.map(ReconciliationService::toExceptionResponse).getContent(),
            page.getNumber(), page.getSize(), page.getTotalElements(), page.getTotalPages());
    }

    @Transactional
    public ReconciliationExceptionResponse resolveException(
            UUID id, ResolveExceptionRequest req, String actor) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.EXCEPTIONS_APPROVE_RESOLUTION);
        ReconciliationException ex = exceptionRepository.findByTenantIdAndId(tenantId, id)
            .orElseThrow(() -> ApiException.notFound("Reconciliation exception " + id));
        if (ex.getStatus() == com.ledgerflow.domain.ExceptionStatus.RESOLVED) {
            throw ApiException.conflict("Exception is already resolved");
        }
        ex.setStatus(com.ledgerflow.domain.ExceptionStatus.RESOLVED);
        ex.setResolutionNotes(req.resolutionNotes());
        if (req.assignedTo() != null) ex.setAssignedTo(req.assignedTo());
        ex.setResolvedBy(actor);
        ex.setResolvedAt(Instant.now());
        ex = exceptionRepository.save(ex);
        auditService.log("EXCEPTION_RESOLVED", "ReconciliationException", id.toString(),
            "Resolved by " + actor + ": " + req.resolutionNotes());
        return toExceptionResponse(ex);
    }

    public static ReconciliationImportResponse toResponse(StatementImport i, boolean replayed) {
        return new ReconciliationImportResponse(i.getId(), i.getFileName(), i.getFileHash(),
            i.getStatus(), i.getTotalRows(), i.getMatchedCount(), i.getExceptionCount(),
            replayed, i.getCreatedAt());
    }

    public static ReconciliationExceptionResponse toExceptionResponse(ReconciliationException e) {
        return new ReconciliationExceptionResponse(
            e.getId(), e.getType().name(), e.getSeverity().name(), e.getStatus().name(),
            e.getStatementLine() == null ? null : e.getStatementLine().getId(),
            e.getPayment() == null ? null : e.getPayment().getId(),
            e.getDescription(), e.getAssignedTo(), e.getResolutionNotes(),
            e.getResolvedBy(), e.getResolvedAt(), e.getCreatedAt());
    }
}
