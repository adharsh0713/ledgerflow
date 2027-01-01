package com.ledgerflow;

import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.CreateSettlementRequest;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.dto.Dtos.SettlementResponse;
import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.JournalEntryRepository;
import com.ledgerflow.domain.ExceptionType;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.ReconciliationExceptionRepository;
import com.ledgerflow.repository.ReconciliationMatchRepository;
import com.ledgerflow.service.LedgerService;
import com.ledgerflow.service.MerchantService;
import com.ledgerflow.service.PaymentService;
import com.ledgerflow.service.ReconciliationService;
import com.ledgerflow.service.SettlementService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests against REAL PostgreSQL via Testcontainers.
 * Requires Docker. Run: mvn test -Dtest=LedgerFlowIntegrationTest
 * (unit tests run without Docker: mvn test -Dtest='!LedgerFlowIntegrationTest')
 *
 * Covers the acceptance table: balanced capture posting, idempotent
 * re-capture, concurrent captures, over-refund rejection, duplicate
 * settlement, exact match, amount mismatch, ambiguous, reimport, malformed.
 */
@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class LedgerFlowIntegrationTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine")
        .withDatabaseName("ledgerflow")
        .withUsername("ledgerflow")
        .withPassword("ledgerflow");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired MerchantService merchantService;
    @Autowired PaymentService paymentService;
    @Autowired SettlementService settlementService;
    @Autowired ReconciliationService reconciliationService;
    @Autowired LedgerService ledgerService;
    @Autowired JournalEntryRepository journalEntryRepository;
    @Autowired PaymentRepository paymentRepository;
    @Autowired ReconciliationMatchRepository matchRepository;
    @Autowired ReconciliationExceptionRepository exceptionRepository;

    private UUID merchantId() {
        return merchantService.create(new CreateMerchantRequest(
            "TEST-" + UUID.randomUUID().toString().substring(0, 8), "Test Merchant", "test@example.com")).id();
    }

    private PaymentResponse capturedPayment(UUID merchantId, String ref, long amountPaise) {
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(merchantId, ref, amountPaise, "INR"), "key-create-" + ref).body();
        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "key-auth-" + ref).body();
        return paymentService.capture(p.id(), new PaymentActionRequest(null, false), "key-cap-" + ref).body();
    }

    @Test
    void normalCaptureProducesExactlyOneBalancedPosting() {
        UUID m = merchantId();
        long before = journalEntryRepository.count();
        PaymentResponse p = capturedPayment(m, "PAY-001", 10_000);
        assertEquals("CAPTURED", p.status());
        assertEquals(200, p.feePaise());
        assertEquals(9_800, p.netPayablePaise());
        assertTrue(ledgerService.findUnbalancedEntryRefs().isEmpty(),
            "every journal entry must balance");
        assertEquals(before + 1, journalEntryRepository.count(), "one capture = one journal entry");
    }

    @Test
    void repeatedCaptureWithSameIdempotencyKeyDoesNotDoublePost() {
        UUID m = merchantId();
        long before = journalEntryRepository.count();
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(m, "PAY-002", 10_000, "INR"), "k-create").body();
        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "k-auth").body();
        PaymentResponse first = paymentService.capture(p.id(), new PaymentActionRequest(null, false), "k-cap").body();
        PaymentResponse second = paymentService.capture(p.id(), new PaymentActionRequest(null, false), "k-cap").body();
        assertEquals(first.id(), second.id());
        assertEquals(before + 1, journalEntryRepository.count(), "replay must not create a second posting");
    }

    @Test
    void sameIdempotencyKeyWithDifferentBodyIsRejected() {
        UUID m = merchantId();
        paymentService.createPayment(new CreatePaymentRequest(m, "PAY-003", 10_000, "INR"), "k-dup").body();
        assertThrows(Exception.class, () ->
            paymentService.createPayment(new CreatePaymentRequest(m, "PAY-003", 20_000, "INR"), "k-dup").body());
    }

    @Test
    void twoConcurrentCapturesProduceOnlyOneEffect() throws Exception {
        UUID m = merchantId();
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(m, "PAY-004", 10_000, "INR"), "k-c-create").body();
        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "k-c-auth").body();
        long before = journalEntryRepository.count();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    paymentService.capture(p.id(), new PaymentActionRequest(null, false), null).body();
                    successes.incrementAndGet();
                } catch (Exception e) {
                    failures.incrementAndGet();
                }
            });
        }
        start.countDown();
        pool.shutdown();
        pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(1, successes.get(), "exactly one capture must succeed");
        assertEquals(1, failures.get(), "the loser must fail, not double-post");
        assertEquals(before + 1, journalEntryRepository.count());
    }

    @Test
    void refundGreaterThanCapturedIsRejected() {
        UUID m = merchantId();
        PaymentResponse p = capturedPayment(m, "PAY-005", 10_000);
        assertThrows(Exception.class, () ->
            paymentService.refund(p.id(), new PaymentActionRequest(10_001L, false), "k-ref").body());
    }

    @Test
    void duplicateSettlementIsRejected() {
        UUID m = merchantId();
        capturedPayment(m, "PAY-006", 10_000);
        var req = new CreateSettlementRequest(m, LocalDate.now().minusDays(1), LocalDate.now(), null);
        SettlementResponse first = settlementService.createSettlement(req, "k-stl-1").body();
        assertEquals("COMPLETED", first.status());
        assertEquals(9_800, first.netPayablePaise());
        assertThrows(Exception.class, () -> settlementService.createSettlement(req, "k-stl-2").body());
    }

    @Test
    void exactMatchReconcilesAndMismatchRaisesException() {
        UUID m = merchantId();
        capturedPayment(m, "PAY-007", 10_000);
        capturedPayment(m, "PAY-008", 25_000);
        // The import also raises one UNMATCHED_INTERNAL exception per
        // captured payment from *earlier* tests that is absent from this
        // file — except payments an earlier import already matched or
        // already flagged (LF-009 dedupe) — so the expected total
        // depends on test order. Count those before importing and add
        // the 1 amount-mismatch from this file.
        var otherIds = paymentRepository.findAll().stream()
            .filter(p -> p.getStatus() == PaymentStatus.CAPTURED
                || p.getStatus() == PaymentStatus.PARTIALLY_REFUNDED)
            .filter(p -> !List.of("PAY-007", "PAY-008").contains(p.getMerchantReference()))
            .map(p -> p.getId())
            .toList();
        var tenantId = com.ledgerflow.security.TenantContextHolder.DEFAULT_TENANT_ID;
        var alreadyMatched = otherIds.isEmpty() ? List.of()
            : matchRepository.findMatchedPaymentIds(tenantId, otherIds);
        var alreadyFlagged = otherIds.isEmpty() ? List.of()
            : exceptionRepository.findPaymentIdsWithUnmatchedInternal(tenantId, otherIds);
        long otherCaptured = otherIds.stream()
            .filter(id -> !alreadyMatched.contains(id) && !alreadyFlagged.contains(id))
            .count();
        String today = LocalDate.now().toString();
        byte[] csv = ("statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "STMT-EX-1,PAY-007,10000,INR," + today + "\n"
            + "STMT-EX-2,PAY-008,24999,INR," + today + "\n").getBytes(StandardCharsets.UTF_8);
        var result = reconciliationService.importStatement(csv, "stmt.csv", "operator");
        assertEquals(1, result.matchedCount());
        assertEquals(1 + otherCaptured, result.exceptionCount()); // PAY-008 amount mismatch + unmatched internals
    }

    @Test
    void reimportOfSameFileIsSafe() {
        UUID m = merchantId();
        capturedPayment(m, "PAY-009", 10_000);
        String today = LocalDate.now().toString();
        byte[] csv = ("statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "STMT-RE-1,PAY-009,10000,INR," + today + "\n").getBytes(StandardCharsets.UTF_8);
        var first = reconciliationService.importStatement(csv, "stmt.csv", "operator");
        var second = reconciliationService.importStatement(csv, "stmt.csv", "operator");
        assertTrue(second.replayed());
        assertEquals(first.id(), second.id());
    }

    @Test
    void malformedStatementIsRejectedEntirely() {
        byte[] csv = ("statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "STMT-1,PAY-010,not-a-number,INR,2026-12-03\n").getBytes(StandardCharsets.UTF_8);
        assertThrows(Exception.class, () -> reconciliationService.importStatement(csv, "bad.csv", "operator"));
    }

    /**
     * LF-009: a later, different statement file must not re-match a
     * payment an earlier import already matched, must not raise
     * UNMATCHED_INTERNAL for it when it is absent, and must not raise a
     * duplicate UNMATCHED_INTERNAL for a payment already flagged.
     */
    @Test
    void laterFileDoesNotRematchOrDuplicateUnmatchedInternal() {
        UUID m = merchantId();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String mainRef = "PAY-XFILE-" + suffix;
        String absentRef = "PAY-XABSENT-" + suffix;
        PaymentResponse main = capturedPayment(m, mainRef, 10_000);
        PaymentResponse absent = capturedPayment(m, absentRef, 7_000);
        String today = LocalDate.now().toString();
        String header = "statement_ref,payment_ref,amount_paise,currency,value_date\n";

        // File 1 matches the main payment; the absent payment is flagged
        // UNMATCHED_INTERNAL once.
        var first = reconciliationService.importStatement(
            (header + "STMT-X1-" + suffix + "," + mainRef + ",10000,INR," + today + "\n")
                .getBytes(StandardCharsets.UTF_8), "stmt-x1.csv", "operator");
        assertEquals(1, first.matchedCount());
        assertEquals(1, matchCountFor(main.id()));
        assertEquals(1, unmatchedInternalCountFor(absent.id()),
            "absent captured payment flagged once");
        assertEquals(0, unmatchedInternalCountFor(main.id()));

        // File 2 (different file) names the same payment again: no
        // re-match, the duplicate row is flagged, and no duplicate
        // UNMATCHED_INTERNAL appears for either payment.
        var second = reconciliationService.importStatement(
            (header + "STMT-X2-" + suffix + "," + mainRef + ",10000,INR," + today + "\n")
                .getBytes(StandardCharsets.UTF_8), "stmt-x2.csv", "operator");
        assertEquals(0, second.matchedCount(),
            "an already-matched payment is never matched a second time");
        assertEquals(1, matchCountFor(main.id()), "still exactly one match row");
        assertEquals(0, unmatchedInternalCountFor(main.id()));
        assertEquals(1, unmatchedInternalCountFor(absent.id()),
            "no duplicate UNMATCHED_INTERNAL on the second import");

        // File 3 does not name the main payment at all: being absent
        // from a later file must not flag an already-matched payment.
        reconciliationService.importStatement(
            (header + "STMT-X3-" + suffix + ",PAY-UNKNOWN-" + suffix + ",100,INR," + today + "\n")
                .getBytes(StandardCharsets.UTF_8), "stmt-x3.csv", "operator");
        assertEquals(1, matchCountFor(main.id()));
        assertEquals(0, unmatchedInternalCountFor(main.id()),
            "already-matched payment absent from a later file is not flagged");
        assertEquals(1, unmatchedInternalCountFor(absent.id()),
            "already-flagged payment is not flagged again");
    }

    private long matchCountFor(UUID paymentId) {
        return matchRepository.findAll().stream()
            .filter(match -> match.getPayment().getId().equals(paymentId))
            .count();
    }

    private long unmatchedInternalCountFor(UUID paymentId) {
        return exceptionRepository.findAll().stream()
            .filter(e -> e.getType() == ExceptionType.UNMATCHED_INTERNAL)
            .filter(e -> e.getPayment() != null && e.getPayment().getId().equals(paymentId))
            .count();
    }

    /**
     * Audit LF-002: explicit amountPaise -1 on capture/refund executed
     * the FULL amount (the -1 "omitted" sentinel leaked to clients).
     * It must be a 400 with state unchanged; omitted still means full.
     */
    @Test
    void negativeCaptureAndRefundAmountsAreRejectedWithStateUnchanged() {
        UUID m = merchantId();
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(m, "PAY-NEG-1", 10_000, "INR"), "k-neg-create").body();
        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "k-neg-auth").body();

        ApiException captureEx = assertThrows(ApiException.class, () ->
            paymentService.capture(p.id(), new PaymentActionRequest(-1L, false), "k-neg-cap"));
        assertEquals(400, captureEx.getStatus().value());
        PaymentResponse afterCapture = paymentService.getPayment(p.id());
        assertEquals("AUTHORIZED", afterCapture.status());
        assertEquals(0, afterCapture.capturedPaise());

        paymentService.capture(p.id(), new PaymentActionRequest(null, false), "k-neg-cap-full").body();
        ApiException refundEx = assertThrows(ApiException.class, () ->
            paymentService.refund(p.id(), new PaymentActionRequest(-1L, false), "k-neg-ref"));
        assertEquals(400, refundEx.getStatus().value());
        assertThrows(ApiException.class, () ->
            paymentService.refund(p.id(), new PaymentActionRequest(-2L, false), "k-neg-ref2"));
        PaymentResponse afterRefund = paymentService.getPayment(p.id());
        assertEquals("CAPTURED", afterRefund.status());
        assertEquals(0, afterRefund.refundedPaise());
        assertEquals(9_800, afterRefund.netPayablePaise());
    }

    /**
     * Audit LF-006: capture 50 (fee 1, net 49), refund 25 + 25. The
     * per-slice fee reversal stranded a 1-paise merchant-payable
     * residual while settlement net was 0. Payable must be exactly 0.
     */
    @Test
    void splitFullRefundLeavesMerchantPayableExactlyZero() {
        UUID m = merchantId();
        PaymentResponse p = capturedPayment(m, "PAY-SPLIT-1", 50);
        assertEquals(1, p.feePaise());
        assertEquals(49, p.netPayablePaise());
        paymentService.refund(p.id(), new PaymentActionRequest(25L, false), "k-split-ref1").body();
        PaymentResponse done = paymentService.refund(
            p.id(), new PaymentActionRequest(25L, false), "k-split-ref2").body();
        assertEquals("REFUNDED", done.status());
        assertEquals(50, done.refundedPaise());
        assertEquals(0, done.netPayablePaise());
        assertEquals(0, ledgerService.merchantLedger(m).merchantPayableBalancePaise(),
            "ledger payable must reach exactly 0 after a split full refund");
        assertTrue(ledgerService.findUnbalancedEntryRefs().isEmpty());
    }

    /**
     * Audit LF-007: a simulated decline returned 422 but the FAILED
     * status was rolled back, leaving the payment CREATED and
     * re-authorizable. FAILED must persist (terminal): a fresh
     * authorize conflicts, and a same-key retry replays the 422.
     */
    @Test
    void failedAuthorisationPersistsFailedAndRetryConflicts() {
        UUID m = merchantId();
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(m, "PAY-FAIL-1", 8_000, "INR"), "k-fail-create").body();

        ApiException ex = assertThrows(ApiException.class, () ->
            paymentService.authorize(p.id(), new PaymentActionRequest(null, true), "k-fail-auth"));
        assertEquals(422, ex.getStatus().value());
        assertEquals("FAILED", paymentService.getPayment(p.id()).status(),
            "declined authorisation must persist FAILED, not roll back to CREATED");

        // Same key + same body replays the stored 422 outcome.
        var replay = paymentService.authorize(
            p.id(), new PaymentActionRequest(null, true), "k-fail-auth");
        assertEquals(422, replay.httpStatus());
        assertEquals("FAILED", replay.body().status());

        // A fresh authorize attempt on terminal FAILED conflicts (409
        // via the invalid-transition mapping).
        IllegalStateException retry = assertThrows(IllegalStateException.class, () ->
            paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "k-fail-retry"));
        assertTrue(retry.getMessage().startsWith("Invalid payment transition"));
        assertEquals("FAILED", paymentService.getPayment(p.id()).status());
    }
}
