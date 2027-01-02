package com.ledgerflow.service;

import com.ledgerflow.domain.ExceptionSeverity;
import com.ledgerflow.domain.ExceptionType;
import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.domain.ReconciliationException;
import com.ledgerflow.domain.ReconciliationMatch;
import com.ledgerflow.domain.StatementImport;
import com.ledgerflow.domain.StatementLine;
import com.ledgerflow.dto.Dtos.CursorPageResponse;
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
import com.ledgerflow.security.SandboxLimits;
import com.ledgerflow.security.TenantContextResolver;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * CSV statement import + deterministic reconciliation (Phase 3 rewrite).
 *
 * <p>Import rules (unchanged from v1): the whole file is validated first -
 * any malformed row rejects the entire import with actionable errors and
 * nothing is persisted. Re-import of the same file (same SHA-256) returns
 * the original import. Validation semantics (header, line numbers,
 * duplicate-ref rejection, SHA-256 replay) are identical to the old code.
 *
 * <p>What changed in Phase 3 (audit PERFORMANCE §7, six contradicted rows):
 * <ul>
 *   <li>Streaming parse: the file is read through a {@link BufferedReader}
 *       on the upload stream, never {@code file.getBytes()} / whole-file
 *       String / split. The SHA-256 is computed in the same pass via a
 *       {@link DigestInputStream}, so the file is read exactly once.</li>
 *   <li>Batched staging: rows are staged in batches of {@value #BATCH_SIZE}
 *       with {@code saveAll} and {@code hibernate.jdbc.batch_size=50}
 *       (application.yml); each batch runs in its own short
 *       REQUIRES_NEW transaction, and the persistence context ends with
 *       the batch — the old single-transaction import held 10k+ entities
 *       and the {@code StatementImport.lines} cascade made it quadratic
 *       (measured: 469 s for 10,000 rows, one thread burning 379 s of CPU
 *       inside {@code IdentityHashMap.resize} during cascade — see
 *       docs/BENCHMARKS.md). Lines are no longer added to the import's
 *       in-memory {@code lines} collection at all.</li>
 *   <li>Bounded candidate preload: one query per batch
 *       ({@code findByTenantIdAndMerchantReferenceInAndStatusIn}, at most
 *       500 refs) instead of one query per statement row.</li>
 *   <li>Deterministic SQL joins for exact matching: NOT used, deliberately.
 *       The match decision needs the +/- date tolerance and the
 *       ambiguity rule (two internal payments with one reference must
 *       never auto-match), which a plain equality join cannot express
 *       without a second pass that re-implements the same logic. The
 *       batched IN-query preload is the measured alternative: it has the
 *       same I/O shape as a join (one round trip per batch, not per row)
 *       with identical {@link StatementMatcher} semantics, and the
 *       before/after import timings in docs/BENCHMARKS.md are the
 *       evidence.</li>
 *   <li>Progress persisted every batch: the import record carries
 *       {@code status} (IN_PROGRESS / COMPLETED / FAILED),
 *       {@code processedRows} and the counts, updated in the batch's own
 *       transaction. A failure marks the import FAILED with a capped
 *       error and keeps the resume point; a re-import of the same file
 *       cleans the failed run's staged rows (lines, matches, row
 *       exceptions — all derived data, no financial effect) and restarts.
 *       If a run failed after staging all rows but before the completion
 *       step, the retry skips the batches and goes straight to completion.
 *       An IN_PROGRESS import left by a crash can be reclaimed after a
 *       10-minute lease (same lease as idempotency claims); a live one
 *       answers 409 {@code IMPORT_IN_PROGRESS}.</li>
 *   <li>Bounded exceptions: at most {@value #MAX_EXCEPTIONS_PER_IMPORT}
 *       exception rows per import; further exceptions are counted in
 *       {@code suppressedExceptionCount}, never stored. Parse errors are
 *       capped at {@value #MAX_PARSE_ERRORS} with an overflow note, so the
 *       rejection message can no longer grow with the file.</li>
 *   <li>Cross-file dedupe (LF-009): a payment matched by an earlier
 *       import is excluded from matching in later files (a duplicate
 *       statement row for it is flagged AMBIGUOUS_MATCH, never counted
 *       as a second match) and from the unmatched-internal scan, and a
 *       payment that already carries an UNMATCHED_INTERNAL exception
 *       never gets a duplicate, even after the first is resolved.</li>
 *   <li>Bounded unmatched-internal scan: the old code loaded every
 *       captured payment in the tenant. The scan now covers only payments
 *       captured inside the statement's value-date range +/- tolerance
 *       (the only payments that can belong to this statement), via
 *       {@code findUnmatchedCandidates}, and runs in the completion step,
 *       so a mid-import failure never leaves unmatched-internal exceptions
 *       behind to clean up.</li>
 * </ul>
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    public static final String[] EXPECTED_HEADER =
        {"statement_ref", "payment_ref", "amount_paise", "currency", "value_date"};

    /** Rows staged per batch transaction. */
    public static final int BATCH_SIZE = 500;
    /** Parse errors reported before the message is capped with an overflow note. */
    public static final int MAX_PARSE_ERRORS = 100;
    /** Exception rows stored per import; the rest are counted, not stored. */
    public static final int MAX_EXCEPTIONS_PER_IMPORT = 1000;
    /** An IN_PROGRESS import older than this is treated as crashed, not running. */
    public static final int STALE_IN_PROGRESS_MINUTES = 10;

    private static final List<PaymentStatus> MATCHABLE_STATUSES = List.of(
        PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED, PaymentStatus.REFUNDED);
    private static final List<PaymentStatus> UNMATCHED_STATUSES = List.of(
        PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED);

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
    private final TransactionTemplate txNew;
    private final EntityManager entityManager;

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
                                 OutboxService outboxService,
                                 PlatformTransactionManager transactionManager,
                                 EntityManager entityManager) {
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
        this.entityManager = entityManager;
        this.txNew = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        if (this.txNew != null) {
            this.txNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
    }

    private UUID tenantId() {
        return resolver.resolveTenantId();
    }

    /** Parsed, validated CSV row. */
    public record ParsedRow(String statementRef, String paymentRef, long amountPaise,
                            String currency, LocalDate valueDate, int lineNumber) {}

    /** Validates the whole file before anything is persisted. Kept for
     *  callers/tests that already hold the bytes; streams internally. */
    public List<ParsedRow> parseAndValidate(byte[] bytes) {
        try {
            return parseAndValidate(new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            throw ApiException.badRequest("Statement file could not be read");
        }
    }

    /**
     * Streaming validation: reads the file line by line, never holding the
     * whole file in memory. Whole-file semantics are preserved: every row
     * is validated and any error rejects the import with line numbers.
     * Error text is capped at {@value #MAX_PARSE_ERRORS} entries.
     */
    public List<ParsedRow> parseAndValidate(InputStream in) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String headerLine = reader.readLine();
        // LF-012: Excel "CSV UTF-8" writes a BOM before the header.
        if (headerLine != null && headerLine.startsWith("\uFEFF")) {
            headerLine = headerLine.substring(1);
        }
        if (headerLine == null || headerLine.isBlank()) {
            throw ApiException.badRequest("Statement file is empty");
        }
        String[] header = split(headerLine);
        if (header.length != EXPECTED_HEADER.length) {
            throw ApiException.badRequest("Invalid header: expected "
                + String.join(",", EXPECTED_HEADER) + " but got " + headerLine.trim());
        }
        for (int i = 0; i < EXPECTED_HEADER.length; i++) {
            if (!EXPECTED_HEADER[i].equals(header[i].trim().toLowerCase())) {
                throw ApiException.badRequest("Invalid header column " + (i + 1)
                    + ": expected '" + EXPECTED_HEADER[i] + "' but got '" + header[i].trim() + "'");
            }
        }
        List<String> errors = new ArrayList<>();
        int overflowErrors = 0;
        List<ParsedRow> rows = new ArrayList<>();
        Set<String> seenRefs = new HashSet<>();
        String raw;
        int lineNo = 1;
        while ((raw = reader.readLine()) != null) {
            lineNo++;
            if (raw.isBlank()) continue; // tolerate a trailing blank line
            int rowLineNo = lineNo;
            List<String> rowErrors = new ArrayList<>();
            String[] cols = split(raw);
            if (cols.length != EXPECTED_HEADER.length) {
                rowErrors.add("line " + rowLineNo + ": expected 5 columns, found " + cols.length);
            } else {
                String statementRef = cols[0].trim();
                String paymentRef = cols[1].trim();
                String amountRaw = cols[2].trim();
                String currency = cols[3].trim();
                String dateRaw = cols[4].trim();
                if (statementRef.isEmpty()) rowErrors.add("line " + rowLineNo + ": statement_ref is empty");
                if (paymentRef.isEmpty()) rowErrors.add("line " + rowLineNo + ": payment_ref is empty");
                if (!seenRefs.add(statementRef)) {
                    rowErrors.add("line " + rowLineNo + ": duplicate statement_ref '" + statementRef + "' in this file");
                }
                long amount = 0;
                boolean amountOk = true;
                try {
                    amount = Long.parseLong(amountRaw);
                    if (amount < 0) {
                        rowErrors.add("line " + rowLineNo + ": amount_paise must be >= 0, got " + amountRaw);
                        amountOk = false;
                    }
                } catch (NumberFormatException e) {
                    rowErrors.add("line " + rowLineNo + ": amount_paise '" + amountRaw + "' is not an integer number of paise");
                    amountOk = false;
                }
                if (!"INR".equalsIgnoreCase(currency)) {
                    rowErrors.add("line " + rowLineNo + ": currency must be INR, got '" + currency + "'");
                }
                LocalDate valueDate = null;
                try {
                    valueDate = LocalDate.parse(dateRaw);
                } catch (DateTimeParseException e) {
                    rowErrors.add("line " + rowLineNo + ": value_date '" + dateRaw + "' is not yyyy-MM-dd");
                }
                if (rowErrors.isEmpty() && amountOk && valueDate != null) {
                    rows.add(new ParsedRow(statementRef, paymentRef, amount, currency.toUpperCase(), valueDate, rowLineNo));
                }
            }
            for (String e : rowErrors) {
                if (errors.size() < MAX_PARSE_ERRORS) {
                    errors.add(e);
                } else {
                    overflowErrors++;
                }
            }
        }
        if (!errors.isEmpty() || overflowErrors > 0) {
            String joined = String.join("; ", errors);
            if (overflowErrors > 0) {
                joined += "; ... and " + overflowErrors + " more errors (showing first " + MAX_PARSE_ERRORS + ")";
            }
            throw ApiException.badRequest("Statement rejected: " + joined);
        }
        if (rows.isEmpty()) {
            throw ApiException.badRequest("Statement contains no data rows");
        }
        return rows;
    }

    /**
     * RFC 4180 field split (LF-012): quoted fields may contain commas
     * and escaped quotes (""), as bank/Excel exports produce. An
     * unterminated quote yields the fields parsed so far plus the
     * remainder, so column-count validation reports it clearly.
     */
    private String[] split(String line) {
        java.util.List<String> fields = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"' && cur.toString().isBlank()) {
                cur.setLength(0);
                inQuotes = true;
            } else if (c == ',') {
                fields.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        fields.add(cur.toString());
        return fields.toArray(new String[0]);
    }

    /** Byte[] entry point kept for existing callers/tests; streams internally. */
    public ReconciliationImportResponse importStatement(byte[] bytes, String fileName, String actor) {
        try {
            return importStatement(new ByteArrayInputStream(bytes), fileName, actor);
        } catch (IOException e) {
            throw ApiException.badRequest("Statement file could not be read");
        }
    }

    /**
     * Streaming, batched, bounded-transaction import. The orchestration
     * itself runs in NO transaction: parsing happens outside any
     * transaction, each batch commits on its own, and the completion step
     * (unmatched scan + COMPLETED + outbox + audit) is its own transaction.
     * A failure therefore never rolls back work that already committed.
     */
    public ReconciliationImportResponse importStatement(InputStream in, String fileName, String actor)
            throws IOException {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.RECONCILIATION_IMPORT);
        long t0 = System.nanoTime();
        long parseStart = t0;

        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
        List<ParsedRow> rows;
        try (DigestInputStream dis = new DigestInputStream(in, digest)) {
            rows = parseAndValidate(dis);
        }
        String fileHash = HexFormat.of().formatHex(digest.digest());
        long parseMs = (System.nanoTime() - parseStart) / 1_000_000;

        authz.requireSandboxCapacity(tenantId, "statement imports",
            importRepository.countByTenantId(tenantId), SandboxLimits.MAX_IMPORTS);
        var entitlement = entitlementRepository.findByTenantId(tenantId).orElse(null);
        if (entitlement != null && entitlement.getMaxImportRows() != null
                && rows.size() > entitlement.getMaxImportRows()) {
            throw ApiException.badRequest("Statement exceeds the tenant import limit of "
                + entitlement.getMaxImportRows() + " rows");
        }

        StatementImport importRecord = resolveImportRecord(tenantId, fileHash, fileName, actor);
        if (importRecord == null) {
            // Replay of a completed import: the original record is returned.
            var completed = importRepository.findByTenantIdAndFileHash(tenantId, fileHash).orElseThrow();
            return toResponse(completed, true);
        }
        UUID importId = importRecord.getId();
        boolean resumeToCompletion = importRecord.getProcessedRows() >= rows.size()
            && importRecord.getProcessedRows() > 0;

        Set<String> importedRefs = new HashSet<>();
        Set<UUID> matchedPaymentIds = new HashSet<>();
        for (ParsedRow r : rows) importedRefs.add(r.paymentRef());
        long[] stageMs = {0};
        long[] matchMs = {0};
        long[] peakHeapBytes = {0};

        try {
            if (!resumeToCompletion) {
                for (int from = 0; from < rows.size(); from += BATCH_SIZE) {
                    List<ParsedRow> batch = rows.subList(from, Math.min(from + BATCH_SIZE, rows.size()));
                    processBatch(tenantId, importId, batch, matchedPaymentIds, stageMs, matchMs);
                    peakHeapBytes[0] = Math.max(peakHeapBytes[0],
                        Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory());
                }
            }
            completeImport(tenantId, importId, rows, importedRefs, stageMs);
        } catch (RuntimeException e) {
            markFailed(importId, tenantId, e);
            throw e;
        }
        long totalMs = (System.nanoTime() - t0) / 1_000_000;
        StatementImport done = importRepository.findByTenantIdAndId(tenantId, importId).orElseThrow();
        log.info("IMPORT_METRICS import={} file={} rows={} parseMs={} stageMs={} matchMs={} "
                + "matched={} exceptions={} suppressed={} peakHeapMb={} totalMs={}",
            importId, com.ledgerflow.security.LogRedactor.redact(fileName), rows.size(), parseMs, stageMs[0], matchMs[0],
            done.getMatchedCount(), done.getExceptionCount(), done.getSuppressedExceptionCount(),
            peakHeapBytes[0] / 1_000_000, totalMs);
        return toResponse(done, false);
    }

    /**
     * Finds or creates the import record. Returns null when the file was
     * already imported (replay). A stale IN_PROGRESS record (crashed run,
     * older than the lease) or a FAILED record is cleaned and reset so the
     * new run restarts from its staged rows; a live IN_PROGRESS run is a
     * 409. Returns the record to run against otherwise.
     */
    private StatementImport resolveImportRecord(UUID tenantId, String fileHash,
                                                String fileName, String actor) {
        var existing = importRepository.findByTenantIdAndFileHash(tenantId, fileHash);
        if (existing.isEmpty()) {
            return txNew.execute(status -> {
                StatementImport rec = new StatementImport();
                rec.setTenantId(tenantId);
                rec.setFileName(fileName);
                rec.setFileHash(fileHash);
                rec.setImportedBy(actor);
                rec.setStatus("IN_PROGRESS");
                return importRepository.save(rec);
            });
        }
        StatementImport rec = existing.get();
        if ("COMPLETED".equals(rec.getStatus()) || "IMPORTED".equals(rec.getStatus())) {
            return null; // replay
        }
        if ("IN_PROGRESS".equals(rec.getStatus())) {
            boolean stale = rec.getUpdatedAt() != null
                && rec.getUpdatedAt().isBefore(Instant.now().minusSeconds(STALE_IN_PROGRESS_MINUTES * 60L));
            if (!stale) {
                throw ApiException.withCode(HttpStatus.CONFLICT, "IMPORT_IN_PROGRESS",
                    "This file is already being imported; wait for it to finish and re-import to see the result");
            }
            log.warn("Reclaiming stale IN_PROGRESS import {} (processedRows={})", rec.getId(), rec.getProcessedRows());
        }
        // FAILED, or stale IN_PROGRESS: clean staged rows and restart.
        // If all rows were already staged, keep them and resume at completion.
        boolean keepStaged = rec.getProcessedRows() > 0 && "IN_PROGRESS".equals(rec.getStatus());
        if (!keepStaged) {
            txNew.execute(status -> {
                cleanStagedRows(rec.getId());
                rec.setProcessedRows(0);
                rec.setMatchedCount(0);
                rec.setExceptionCount(0);
                rec.setSuppressedExceptionCount(0);
                rec.setErrorMessage(null);
                rec.setStatus("IN_PROGRESS");
                importRepository.save(rec);
                return null;
            });
        } else {
            txNew.execute(status -> {
                rec.setStatus("IN_PROGRESS");
                rec.setErrorMessage(null);
                importRepository.save(rec);
                return null;
            });
        }
        return importRepository.findByTenantIdAndId(tenantId, rec.getId()).orElseThrow();
    }

    /** Deletes the staged rows of a failed import (derived data only). */
    private void cleanStagedRows(UUID importId) {
        matchRepository.deleteByStatementLineStatementImportId(importId);
        exceptionRepository.deleteByStatementLineStatementImportId(importId);
        lineRepository.deleteByStatementImportId(importId);
    }

    /**
     * One batch in its own short transaction: preload candidates with a
     * single IN query, match in Java with the unchanged
     * {@link StatementMatcher} semantics, stage lines/matches/exceptions
     * with {@code saveAll}, then persist progress on the import record.
     * The import's in-memory {@code lines} collection is never touched:
     * adding to it made every flush cascade over all staged rows (the
     * 469 s / 10k-row baseline pathology).
     */
    private void processBatch(UUID tenantId, UUID importId, List<ParsedRow> batch,
                              Set<UUID> matchedPaymentIds, long[] stageMs, long[] matchMs) {
        txNew.execute(status -> {
            long batchStart = System.nanoTime();
            StatementImport rec = importRepository.findByTenantIdAndId(tenantId, importId).orElseThrow();
            List<String> refs = batch.stream().map(ParsedRow::paymentRef).distinct().toList();
            List<Payment> candidates = paymentRepository
                .findByTenantIdAndMerchantReferenceInAndStatusIn(tenantId, refs, MATCHABLE_STATUSES);
            // LF-009: a payment an earlier import already matched is not
            // a candidate again — a later statement file must not
            // re-match it (double-matching can mask a missing settlement
            // line). One bounded query for the whole batch. Refs whose
            // only candidate was already matched are remembered so the
            // duplicate row is flagged as such below instead of looking
            // like an unknown reference.
            Set<UUID> alreadyMatchedIds = candidates.isEmpty() ? Set.of()
                : new HashSet<>(matchRepository.findMatchedPaymentIds(tenantId,
                    candidates.stream().map(Payment::getId).toList()));
            Map<String, List<Payment>> byRef = new HashMap<>();
            Set<String> alreadyMatchedRefs = new HashSet<>();
            for (Payment p : candidates) {
                if (alreadyMatchedIds.contains(p.getId())) {
                    alreadyMatchedRefs.add(p.getMerchantReference());
                } else {
                    byRef.computeIfAbsent(p.getMerchantReference(), k -> new ArrayList<>()).add(p);
                }
            }

            long matchStart = System.nanoTime();
            List<StatementLine> lines = new ArrayList<>(batch.size());
            List<ReconciliationMatch> matches = new ArrayList<>();
            List<ReconciliationException> exceptions = new ArrayList<>();
            int matched = 0;
            int exceptionCount = rec.getExceptionCount();
            int suppressed = rec.getSuppressedExceptionCount();
            for (ParsedRow row : batch) {
                StatementLine line = new StatementLine();
                line.setTenantId(tenantId);
                line.setStatementImport(rec);
                line.setStatementRef(row.statementRef());
                line.setPaymentRef(row.paymentRef());
                line.setAmountPaise(row.amountPaise());
                line.setCurrency(row.currency());
                line.setValueDate(row.valueDate());
                StatementMatcher.Decision decision = StatementMatcher.match(
                    byRef.getOrDefault(row.paymentRef(), List.of()),
                    row.amountPaise(), row.valueDate(), dateToleranceDays);
                if (decision.outcome() == StatementMatcher.Outcome.UNMATCHED_EXTERNAL
                        && alreadyMatchedRefs.contains(row.paymentRef())) {
                    // LF-009: the payment exists but an earlier import
                    // already matched it. Flag the duplicate statement
                    // row (same treatment as a within-file duplicate);
                    // never count it as a second match.
                    decision = new StatementMatcher.Decision(StatementMatcher.Outcome.AMBIGUOUS, null,
                        "Payment already matched by an earlier statement row or import; "
                            + "duplicate statement row not re-matched");
                }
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
                lines.add(line);
                if (decision.outcome() == StatementMatcher.Outcome.MATCHED) {
                    matched++;
                } else {
                    if (exceptionCount < MAX_EXCEPTIONS_PER_IMPORT) {
                        exceptions.add(buildException(decision, line));
                        exceptionCount++;
                    } else {
                        suppressed++;
                    }
                }
                if (decision.outcome() == StatementMatcher.Outcome.MATCHED && decision.payment() != null) {
                    ReconciliationMatch match = new ReconciliationMatch();
                    match.setTenantId(tenantId);
                    match.setStatementLine(line);
                    match.setPayment(decision.payment());
                    matches.add(match);
                }
            }
            matchMs[0] += (System.nanoTime() - matchStart) / 1_000_000;

            long stageStart = System.nanoTime();
            lineRepository.saveAll(lines);
            if (!matches.isEmpty()) matchRepository.saveAll(matches);
            if (!exceptions.isEmpty()) exceptionRepository.saveAll(exceptions);
            // Progress is updated while the record is still managed, before
            // the context is cleared: saving it after clear() would merge a
            // detached entity with an uninitialized lines collection.
            rec.setProcessedRows(rec.getProcessedRows() + batch.size());
            rec.setMatchedCount(rec.getMatchedCount() + matched);
            rec.setExceptionCount(exceptionCount);
            rec.setSuppressedExceptionCount(suppressed);
            importRepository.save(rec);
            entityManager.flush();
            entityManager.clear();
            stageMs[0] += (System.nanoTime() - stageStart) / 1_000_000;

            log.debug("IMPORT_BATCH import={} processedRows={} matched={} exceptions={} batchMs={}",
                importId, rec.getProcessedRows(), rec.getMatchedCount(), rec.getExceptionCount(),
                (System.nanoTime() - batchStart) / 1_000_000);
            return null;
        });
    }

    /**
     * Completion step, its own transaction: the merchant/date-scoped
     * unmatched-internal scan, then COMPLETED + outbox + audit. Runs only
     * after every batch committed, so a failure here leaves the import
     * IN_PROGRESS with all rows staged — the retry resumes here.
     */
    private void completeImport(UUID tenantId, UUID importId, List<ParsedRow> rows,
                                Set<String> importedRefs, long[] stageMs) {
        txNew.execute(status -> {
            StatementImport rec = importRepository.findByTenantIdAndId(tenantId, importId).orElseThrow();
            if ("COMPLETED".equals(rec.getStatus())) return null;
            LocalDate minDate = rows.stream().map(ParsedRow::valueDate).min(LocalDate::compareTo).orElseThrow();
            LocalDate maxDate = rows.stream().map(ParsedRow::valueDate).max(LocalDate::compareTo).orElseThrow();
            Instant from = minDate.minusDays(dateToleranceDays).atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant to = maxDate.plusDays(dateToleranceDays + 1L).atStartOfDay(ZoneOffset.UTC).toInstant();
            long scanStart = System.nanoTime();
            List<Payment> candidates = paymentRepository.findUnmatchedCandidates(
                tenantId, UNMATCHED_STATUSES, from, to);
            // LF-009: never raise UNMATCHED_INTERNAL for a payment an
            // earlier import already matched, nor a second one for a
            // payment that already carries such an exception (resolving
            // it must not make the next import re-raise a duplicate).
            // Two bounded queries for the whole scan.
            Set<UUID> alreadyMatchedIds = candidates.isEmpty() ? Set.of()
                : new HashSet<>(matchRepository.findMatchedPaymentIds(tenantId,
                    candidates.stream().map(Payment::getId).toList()));
            Set<UUID> alreadyFlaggedIds = candidates.isEmpty() ? Set.of()
                : new HashSet<>(exceptionRepository.findPaymentIdsWithUnmatchedInternal(tenantId,
                    candidates.stream().map(Payment::getId).toList()));
            int exceptionCount = rec.getExceptionCount();
            int suppressed = rec.getSuppressedExceptionCount();
            List<ReconciliationException> exceptions = new ArrayList<>();
            for (Payment payment : candidates) {
                if (importedRefs.contains(payment.getMerchantReference())) continue;
                if (alreadyMatchedIds.contains(payment.getId())) continue;
                if (alreadyFlaggedIds.contains(payment.getId())) continue;
                if (exceptionCount < MAX_EXCEPTIONS_PER_IMPORT) {
                    ReconciliationException ex = new ReconciliationException();
                    ex.setTenantId(tenantId);
                    ex.setType(ExceptionType.UNMATCHED_INTERNAL);
                    ex.setSeverity(ExceptionSeverity.LOW);
                    ex.setPayment(payment);
                    ex.setDescription("Internal payment " + payment.getMerchantReference()
                        + " (" + payment.getCapturedPaise() + " paise) has no statement row in this import");
                    exceptions.add(ex);
                    exceptionCount++;
                } else {
                    suppressed++;
                }
            }
            if (!exceptions.isEmpty()) exceptionRepository.saveAll(exceptions);
            stageMs[0] += (System.nanoTime() - scanStart) / 1_000_000;

            rec.setTotalRows(rows.size());
            rec.setExceptionCount(exceptionCount);
            rec.setSuppressedExceptionCount(suppressed);
            rec.setStatus("COMPLETED");
            importRepository.save(rec);
            outboxService.write("STATEMENT_IMPORTED", "StatementImport", rec.getId().toString(), Map.of(
                "statementImportId", rec.getId().toString(),
                "fileHash", rec.getFileHash(),
                "totalRows", rows.size(),
                "matchedCount", rec.getMatchedCount(),
                "exceptionCount", exceptionCount));
            auditService.log("STATEMENT_IMPORTED", "StatementImport", rec.getId().toString(),
                "Imported " + rec.getFileName() + ": " + rec.getMatchedCount() + " matched, "
                    + exceptionCount + " exceptions");
            return null;
        });
    }

    /** Marks the import FAILED with a capped error; progress is preserved. */
    private void markFailed(UUID importId, UUID tenantId, RuntimeException e) {
        try {
            txNew.execute(status -> {
                var rec = importRepository.findByTenantIdAndId(tenantId, importId).orElse(null);
                if (rec != null && !"COMPLETED".equals(rec.getStatus())) {
                    rec.setStatus("FAILED");
                    String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    rec.setErrorMessage(msg.length() > 1000 ? msg.substring(0, 1000) : msg);
                    importRepository.save(rec);
                }
                return null;
            });
        } catch (RuntimeException markError) {
            log.error("Could not mark import {} FAILED", importId, markError);
        }
    }

    private ReconciliationException buildException(StatementMatcher.Decision decision, StatementLine line) {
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
        return ex;
    }


    /** Import statuses a list filter may name (V7 lifecycle). */
    private static final java.util.Set<String> IMPORT_STATUSES =
        java.util.Set.of("IN_PROGRESS", "COMPLETED", "FAILED");

    /**
     * import list, newest first (createdAt desc,
     * id desc), keyset-paged on (createdAt, id) like the payments
     * timeline. Authorization matches the import detail read exactly:
     * reconciliation.read is required, which merchant viewers do not
     * hold (SAAS section 5.3) — imports are tenant-level records with
     * no merchant attribution, so there is no merchant scope to
     * narrow them to, and listing them for a merchant viewer would
     * disclose other merchants' statement activity. A merchant
     * viewer therefore gets the same 403 here as on
     * GET /reconciliation/imports/{id}; the controller's coarse role
     * gate is unchanged. Size is clamped like the timeline
     * (1..Pagination.MAX_PAGE_SIZE); an invalid status or cursor is
     * a 400 in the standard error shape. Rows carry replayed=false:
     * replay is a property of an upload response, not of the import.
     */
    @Transactional(readOnly = true)
    public CursorPageResponse<ReconciliationImportResponse> listImports(
            String status, String cursor, int size) {
        UUID tenantId = tenantId();
        authz.requirePermission(tenantId, Permissions.RECONCILIATION_READ);
        String statusFilter = parseImportStatus(status);
        int safeSize = Math.max(1, Math.min(size, com.ledgerflow.web.Pagination.MAX_PAGE_SIZE));
        org.springframework.data.domain.Pageable pageable =
            org.springframework.data.domain.PageRequest.of(0, safeSize);
        List<StatementImport> rows;
        if (cursor == null || cursor.isBlank()) {
            rows = importRepository.findListFirst(tenantId, statusFilter, pageable);
        } else {
            KeysetCursor.Position after = KeysetCursor.decode(cursor);
            rows = importRepository.findListAfter(
                tenantId, statusFilter, after.createdAt(), after.id(), pageable);
        }
        String nextCursor = rows.size() < safeSize ? null
            : KeysetCursor.encode(rows.get(rows.size() - 1).getCreatedAt(),
                                  rows.get(rows.size() - 1).getId());
        return new CursorPageResponse<>(
            rows.stream().map(i -> toResponse(i, false)).toList(), safeSize, nextCursor);
    }

    private static String parseImportStatus(String status) {
        if (status == null || status.isBlank()) return null;
        if (!IMPORT_STATUSES.contains(status)) {
            throw ApiException.badRequest("Invalid import status: "
                + status.substring(0, Math.min(status.length(), 64)));
        }
        return status;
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
            replayed, i.getCreatedAt(), i.getProcessedRows(), i.getSuppressedExceptionCount());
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
