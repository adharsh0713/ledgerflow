package com.ledgerflow;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.domain.JournalEntry;
import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.CreateSettlementRequest;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.dto.Dtos.SettlementResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.JournalEntryRepository;
import com.ledgerflow.repository.OutboxEventRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.repository.SettlementItemRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.security.LedgerFlowPrincipal;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.service.AdjustmentService;
import com.ledgerflow.service.LedgerService;
import com.ledgerflow.service.MerchantService;
import com.ledgerflow.service.PaymentService;
import com.ledgerflow.service.PayoutService;
import com.ledgerflow.service.SettlementService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reliability and failure-mode tests (Phase 2) against REAL PostgreSQL
 * via Testcontainers: successful refund, concurrent refunds, concurrent
 * settlements, the Asia/Kolkata cutoff boundary, same-key settlement
 * replay, DB-failure rollback, idempotency in-progress, the payout
 * lifecycle, the approval-persistence fix, and settlement preview.
 *
 * <p>Requires Docker. Run: {@code mvn test -Dtest=ReliabilityIntegrationTest}
 * <p>NOT executed in the sandbox (no Docker there): authored in Phase 2,
 * execution deferred to the user's Windows Docker machine or CI (Phase 6).
 * Never treat these tests as passing until they have actually run.
 *
 * <p>Time is fixed for this class (2026-12-03T18:29:59Z — exactly the
 * Asia/Kolkata 23:59:59 cutoff for 2026-12-03), so every capture lands on
 * the boundary instant and the boundary test can move one payment 1
 * second past it. The rollback / in-progress tests use a test-only
 * LedgerService subclass (no production hook): it throws, or blocks on a
 * latch, after the journal entry is inserted — see TestLedgerService.
 */
@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
@Import({ReliabilityIntegrationTest.FixedClockConfig.class,
    ReliabilityIntegrationTest.TestLedgerConfig.class})
class ReliabilityIntegrationTest {

    /** 2026-12-03 23:59:59 Asia/Kolkata == 2026-12-03 18:29:59 UTC. */
    static final Instant FIXED_NOW = Instant.parse("2026-12-03T18:29:59Z");
    static final LocalDate DAY = LocalDate.of(2026, 12, 3);

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

    /**
     * Test-only LedgerService: no production seam. The flags are set by
     * individual tests and cleared in {@link #clearTestHooks}; production
     * code never sees them.
     */
    static class TestLedgerService extends LedgerService {
        // Static: the injected bean is a CGLIB transactional proxy whose
        // instance fields are never initialised, so instance state set
        // from the test would not reach the target object.
        static volatile boolean failAfterPost = false;
        static volatile boolean blockInPost = false;
        static volatile CountDownLatch enteredPost = new CountDownLatch(1);
        static volatile CountDownLatch releasePost = new CountDownLatch(1);

        TestLedgerService(com.ledgerflow.repository.JournalEntryRepository journals,
                          com.ledgerflow.repository.LedgerAccountRepository accounts,
                          PaymentRepository payments,
                          com.ledgerflow.repository.SettlementBatchRepository batches,
                          com.ledgerflow.security.MerchantScopeService scope,
                          Clock clock) {
            super(journals, accounts, payments, batches, scope, clock);
        }

        void armBlock() {
            enteredPost = new CountDownLatch(1);
            releasePost = new CountDownLatch(1);
            blockInPost = true;
        }

        void clear() {
            failAfterPost = false;
            blockInPost = false;
            releasePost.countDown();
        }

        @Override
        public JournalEntry postCapture(Payment payment) {
            JournalEntry entry = super.postCapture(payment);
            if (blockInPost) {
                enteredPost.countDown();
                try {
                    // Wait for the test to release us; on timeout proceed
                    // so the transaction can finish instead of hanging.
                    releasePost.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("blocked capture interrupted", e);
                }
            }
            if (failAfterPost) {
                throw new IllegalStateException("injected failure after journal insert (test only)");
            }
            return entry;
        }
    }

    @TestConfiguration
    static class TestLedgerConfig {
        @Bean
        @Primary
        LedgerService testLedgerService(
                com.ledgerflow.repository.JournalEntryRepository journals,
                com.ledgerflow.repository.LedgerAccountRepository accounts,
                PaymentRepository payments,
                com.ledgerflow.repository.SettlementBatchRepository batches,
                com.ledgerflow.security.MerchantScopeService scope,
                Clock clock) {
            return new TestLedgerService(journals, accounts, payments, batches, scope, clock);
        }
    }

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
    @Autowired PayoutService payoutService;
    @Autowired AdjustmentService adjustmentService;
    @Autowired LedgerService ledgerService;
    @Autowired JournalEntryRepository journalEntryRepository;
    @Autowired PaymentRepository paymentRepository;
    @Autowired SettlementBatchRepository batchRepository;
    @Autowired SettlementItemRepository itemRepository;
    @Autowired OutboxEventRepository outboxRepository;
    @Autowired AppUserRepository userRepository;
    @Autowired TenantMembershipRepository membershipRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void clearTestHooks() {
        if (ledgerService instanceof TestLedgerService testLedger) testLedger.clear();
        SecurityContextHolder.clearContext();
        TenantContextHolder.clear();
    }

    // ------------------------------------------------------------ helpers
    private UUID merchantId() {
        return merchantService.create(new CreateMerchantRequest(
            "REL-" + UUID.randomUUID().toString().substring(0, 8), "Reliability Merchant", "rel@example.com")).id();
    }

    private PaymentResponse capturedPayment(UUID merchantId, String ref, long amountPaise) {
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(merchantId, ref, amountPaise, "INR"), "key-create-" + ref).body();
        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "key-auth-" + ref).body();
        return paymentService.capture(p.id(), new PaymentActionRequest(null, false), "key-cap-" + ref).body();
    }

    private UUID createUserInTenant(UUID tenantId, String role) {
        AppUser u = new AppUser();
        u.setUsername("rel-user-" + UUID.randomUUID().toString().substring(0, 8));
        u.setEmail(u.getUsername() + "@example.com");
        u.setPasswordHash(passwordEncoder.encode("password-123"));
        u = userRepository.save(u);
        TenantMembership m = new TenantMembership();
        m.setTenantId(tenantId);
        m.setUserId(u.getId());
        m.setRole(role);
        m.setStatus("ACTIVE");
        membershipRepository.save(m);
        return u.getId();
    }

    private void authenticate(UUID userId, UUID tenantId, String role) {
        LedgerFlowPrincipal p = LedgerFlowPrincipal.forUser(userId, "u-" + userId.toString().substring(0, 8),
            "u@example.com", "U", "hash", true, List.of(),
            List.of(new LedgerFlowPrincipal.MembershipView(tenantId, "t", "T", role, "ACTIVE")));
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
        TenantContextHolder.set(tenantId);
    }

    private long journalCount() {
        return journalEntryRepository.count();
    }

    private long outboxCount(String eventType) {
        Integer n = jdbc.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE event_type = ?", Integer.class, eventType);
        return n == null ? 0 : n;
    }

    // ------------------------------------------------------------- refund
    @Test
    void successfulRefundReversesFeeAndBalances() {
        UUID m = merchantId();
        PaymentResponse p = capturedPayment(m, "REL-REF-1", 10_000);
        long before = journalCount();

        PaymentResponse refunded = paymentService.refund(
            p.id(), new PaymentActionRequest(4_000L, false), "k-rel-ref-1").body();

        assertEquals("PARTIALLY_REFUNDED", refunded.status());
        assertEquals(4_000, refunded.refundedPaise());
        assertEquals(6_000, refunded.refundablePaise());
        assertEquals(200, refunded.feePaise(), "capture fee stays 200; the refund reverses 80 of it");
        assertEquals(before + 1, journalCount(), "one refund = one journal entry");
        assertTrue(ledgerService.findUnbalancedEntryRefs().isEmpty(), "every entry must balance");

        // The refund entry itself: Dr Merchant Payable 3920 / Dr Fee Revenue 80 / Cr Processor Receivable 4000.
        var entries = journalEntryRepository.findByTenantIdAndBusinessRefInOrderByPostedAtAsc(
            TenantContextHolder.DEFAULT_TENANT_ID, List.of(p.id().toString()));
        var refundEntry = entries.stream()
            .filter(e -> e.getDescription() != null && e.getDescription().startsWith("Refund"))
            .findFirst().orElseThrow();
        // Lines are lazy and the test runs outside a session: read the
        // posted amounts back with SQL instead of the entity graph.
        Long credits = jdbc.queryForObject(
            "SELECT COALESCE(SUM(credit_paise),0) FROM journal_entry_lines"
                + " WHERE journal_entry_id = ?", Long.class, refundEntry.getId());
        Long debits = jdbc.queryForObject(
            "SELECT COALESCE(SUM(debit_paise),0) FROM journal_entry_lines"
                + " WHERE journal_entry_id = ?", Long.class, refundEntry.getId());
        assertEquals(4_000, credits);
        assertEquals(4_000, debits);
        Long payableDebit = jdbc.queryForObject(
            "SELECT COALESCE(SUM(l.debit_paise),0) FROM journal_entry_lines l"
                + " JOIN ledger_accounts a ON a.id = l.ledger_account_id"
                + " WHERE l.journal_entry_id = ? AND a.code = '2000'",
            Long.class, refundEntry.getId());
        assertEquals(3_920, payableDebit);
        Long feeDebit = jdbc.queryForObject(
            "SELECT COALESCE(SUM(l.debit_paise),0) FROM journal_entry_lines l"
                + " JOIN ledger_accounts a ON a.id = l.ledger_account_id"
                + " WHERE l.journal_entry_id = ? AND a.code = '3000'",
            Long.class, refundEntry.getId());
        assertEquals(80, feeDebit);
        // Merchant payable: 9800 after capture, 5880 after the refund.
        assertEquals(5_880, ledgerService.merchantLedger(m).merchantPayableBalancePaise());
        assertEquals(1, outboxCount("PAYMENT_REFUNDED"), "one outbox event for the refund");
    }

    @Test
    void concurrentRefundsNeverExceedCapturedAmount() throws Exception {
        UUID m = merchantId();
        PaymentResponse p = capturedPayment(m, "REL-REF-2", 10_000);
        long before = journalCount();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            String key = "k-conc-ref-" + i + "-" + p.id();
            pool.submit(() -> {
                try {
                    start.await();
                    paymentService.refund(p.id(), new PaymentActionRequest(6_000L, false), key).body();
                    successes.incrementAndGet();
                } catch (Exception e) {
                    failures.incrementAndGet();
                }
            });
        }
        start.countDown();
        pool.shutdown();
        pool.awaitTermination(30, TimeUnit.SECONDS);
        assertEquals(1, successes.get(), "exactly one 6000 refund must succeed");
        assertEquals(1, failures.get(), "the other must fail, not over-refund");
        PaymentResponse after = paymentService.getPayment(p.id());
        assertEquals(6_000, after.refundedPaise(), "cumulative refund never exceeds the capture");
        assertEquals(before + 1, journalCount());
        assertTrue(ledgerService.findUnbalancedEntryRefs().isEmpty());
    }

    // --------------------------------------------------------- settlement
    @Test
    void concurrentSettlementsAllocateEachPaymentOnce() throws Exception {
        UUID m = merchantId();
        PaymentResponse p1 = capturedPayment(m, "REL-STL-A", 10_000);
        PaymentResponse p2 = capturedPayment(m, "REL-STL-B", 10_000);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        List<CreateSettlementRequest> requests = List.of(
            new CreateSettlementRequest(m, DAY.minusDays(2), DAY, null),
            new CreateSettlementRequest(m, DAY, DAY.plusDays(2), null));
        for (int i = 0; i < 2; i++) {
            int idx = i;
            pool.submit(() -> {
                try {
                    start.await();
                    settlementService.createSettlement(requests.get(idx), "k-conc-stl-" + idx).body();
                    successes.incrementAndGet();
                } catch (Exception e) {
                    failures.incrementAndGet();
                }
            });
        }
        start.countDown();
        pool.shutdown();
        pool.awaitTermination(30, TimeUnit.SECONDS);
        assertEquals(1, successes.get(), "exactly one overlapping settlement must win");
        assertEquals(1, failures.get(), "the loser must fail (no eligible payments left)");
        assertEquals(1, itemRepository.findAll().stream()
            .filter(i -> i.getPayment().getId().equals(p1.id())).count(),
            "payment 1 allocated to exactly one batch");
        assertEquals(1, itemRepository.findAll().stream()
            .filter(i -> i.getPayment().getId().equals(p2.id())).count(),
            "payment 2 allocated to exactly one batch");
        assertTrue(ledgerService.findUnbalancedEntryRefs().isEmpty());
    }

    @Test
    void settlementCutoffBoundaryIsAsiaKolkata() {
        UUID m = merchantId();
        PaymentResponse atCutoff = capturedPayment(m, "REL-CUT-1", 10_000);
        PaymentResponse afterCutoff = capturedPayment(m, "REL-CUT-2", 10_000);
        // Both were captured at the fixed clock (exactly the cutoff).
        // Move the second one 1 second past it.
        jdbc.update("UPDATE payments SET captured_at = ? WHERE id = ?",
            Timestamp.from(FIXED_NOW.plusSeconds(1)), afterCutoff.id());

        SettlementResponse batch = settlementService.createSettlement(
            new CreateSettlementRequest(m, DAY.minusDays(2), DAY, null), "k-cut-1").body();

        assertEquals(1, batch.itemCount(), "only the payment captured at the cutoff is included");
        assertEquals(atCutoff.id(), batch.items().get(0).paymentId());
        assertEquals(FIXED_NOW, batch.cutoffAt(), "cutoff is period-end 23:59:59 Asia/Kolkata");
        assertEquals("Asia/Kolkata", batch.cutoffTimezone());
        assertEquals("PERIOD_END_23_59_59_ASIA_KOLKATA", batch.cutoffPolicy());
        assertEquals(9_800, batch.netPayablePaise());
    }

    @Test
    void settlementPreviewDoesNotCreateAnything() {
        UUID m = merchantId();
        capturedPayment(m, "REL-PREV-1", 10_000);
        long batchesBefore = batchRepository.count();
        long journalsBefore = journalCount();

        var preview = settlementService.previewSettlement(
            new CreateSettlementRequest(m, DAY.minusDays(2), DAY, null));

        assertEquals(1, preview.itemCount());
        assertEquals(10_000, preview.grossAmountPaise());
        assertEquals(200, preview.feeAmountPaise());
        assertEquals(9_800, preview.netPayablePaise());
        assertEquals("Asia/Kolkata", preview.cutoffTimezone());
        assertEquals(batchesBefore, batchRepository.count(), "preview creates no batch");
        assertEquals(journalsBefore, journalCount(), "preview posts no journal entry");

        SettlementResponse created = settlementService.createSettlement(
            new CreateSettlementRequest(m, DAY.minusDays(2), DAY, null), "k-prev-1").body();
        assertEquals(preview.grossAmountPaise(), created.grossAmountPaise());
        assertEquals(preview.netPayablePaise(), created.netPayablePaise());
        assertEquals(preview.itemCount(), created.itemCount());
    }

    @Test
    void sameKeySettlementReplayReturnsOriginalBatch() {
        UUID m = merchantId();
        capturedPayment(m, "REL-REPLAY-1", 10_000);
        var req = new CreateSettlementRequest(m, DAY.minusDays(2), DAY, null);
        long journalsBefore = journalCount();
        long outboxBefore = outboxCount("SETTLEMENT_CREATED");

        var first = settlementService.createSettlement(req, "k-stl-replay");
        var second = settlementService.createSettlement(req, "k-stl-replay");

        assertTrue(second.replayed(), "same key + same body replays");
        assertEquals(201, second.httpStatus(), "replay returns the STORED status, not a 409");
        assertEquals(first.body().id(), second.body().id(), "the ORIGINAL batch is returned");
        assertEquals(journalsBefore + 1, journalCount(), "no second settlement posting");
        assertEquals(outboxBefore + 1, outboxCount("SETTLEMENT_CREATED"), "no second outbox event");
        assertTrue(batchRepository.findByTenantIdAndMerchantIdAndPeriodStartAndPeriodEnd(
            TenantContextHolder.DEFAULT_TENANT_ID, m, DAY.minusDays(2), DAY).isPresent(),
            "one batch for the period");
    }

    // --------------------------------------------------------- rollback
    @Test
    void dbFailureAfterJournalInsertRollsEverythingBack() {
        UUID m = merchantId();
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(m, "REL-ROLL-1", 10_000, "INR"), "k-roll-create").body();
        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "k-roll-auth").body();
        long journalsBefore = journalCount();
        TestLedgerService testLedger = (TestLedgerService) ledgerService;
        testLedger.failAfterPost = true;
        try {
            assertThrows(IllegalStateException.class, () ->
                paymentService.capture(p.id(), new PaymentActionRequest(null, false), "k-roll-cap").body());
        } finally {
            testLedger.failAfterPost = false;
        }

        assertEquals("AUTHORIZED", paymentService.getPayment(p.id()).status(),
            "payment state rolls back");
        assertEquals(journalsBefore, journalCount(), "journal header and lines roll back");
        assertTrue(ledgerService.findUnbalancedEntryRefs().isEmpty());
        Integer auditRows = jdbc.queryForObject(
            "SELECT count(*) FROM audit_logs WHERE action = 'PAYMENT_CAPTURED' AND entity_id = ?",
            Integer.class, p.id().toString());
        assertEquals(0, auditRows, "audit rolls back");
        Integer completed = jdbc.queryForObject(
            "SELECT count(*) FROM idempotency_records WHERE idempotency_key = ? AND status = 'COMPLETED'",
            Integer.class, "k-roll-cap");
        assertEquals(0, completed, "idempotency record rolls back (or was released)");
        // The payment is uncorrupted: a fresh capture with a new key works.
        PaymentResponse captured = paymentService.capture(
            p.id(), new PaymentActionRequest(null, false), "k-roll-cap-2").body();
        assertEquals("CAPTURED", captured.status());
        assertEquals(journalsBefore + 1, journalCount());
    }

    // ------------------------------------------------------ in-progress
    @Test
    void duplicateKeyWhileInProgressReturns409InProgress() throws Exception {
        UUID m = merchantId();
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(m, "REL-PROG-1", 10_000, "INR"), "k-prog-create").body();
        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "k-prog-auth").body();
        long journalsBefore = journalCount();
        TestLedgerService testLedger = (TestLedgerService) ledgerService;
        testLedger.armBlock();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<PaymentResponse> first = pool.submit(() ->
            paymentService.capture(p.id(), new PaymentActionRequest(null, false), "k-prog-cap").body());
        try {
            assertTrue(testLedger.enteredPost.await(15, TimeUnit.SECONDS),
                "first capture must reach the journal insert");
            // Same key, same body, while the first request is in progress.
            ApiException inProgress = assertThrows(ApiException.class, () ->
                paymentService.capture(p.id(), new PaymentActionRequest(null, false), "k-prog-cap").body());
            assertEquals(HttpStatus.CONFLICT, inProgress.getStatus());
            assertEquals("IDEMPOTENCY_IN_PROGRESS", inProgress.getCode());
            assertEquals(journalsBefore, journalCount(),
                "the duplicate started no second operation");
            assertEquals("AUTHORIZED", paymentService.getPayment(p.id()).status(),
                "the first capture has not committed yet");
        } finally {
            testLedger.releasePost.countDown();
        }
        PaymentResponse done = first.get(30, TimeUnit.SECONDS);
        assertEquals("CAPTURED", done.status());
        assertEquals(journalsBefore + 1, journalCount(), "exactly one capture posting");
        pool.shutdown();
    }

    // ------------------------------------------------------------ payout
    @Test
    void payoutAttemptRetriesAndPostsExactlyOnce() {
        UUID m = merchantId();
        capturedPayment(m, "REL-PAY-1", 10_000);
        SettlementResponse batch = settlementService.createSettlement(
            new CreateSettlementRequest(m, DAY.minusDays(2), DAY, null), "k-pay-stl-1").body();

        var failed = payoutService.createPayoutAttempt(batch.id(),
            new com.ledgerflow.dto.Dtos.PayoutRequest(true), "k-pay-1").body();
        assertEquals("FAILED", failed.status());
        assertEquals(1, failed.attemptNumber());

        var succeeded = payoutService.createPayoutAttempt(batch.id(),
            new com.ledgerflow.dto.Dtos.PayoutRequest(false), "k-pay-2").body();
        assertEquals("SUCCEEDED", succeeded.status());
        assertEquals(2, succeeded.attemptNumber());

        Integer payoutEntries = jdbc.queryForObject(
            "SELECT count(*) FROM journal_entries WHERE business_ref = ? AND business_type = 'PAYOUT'",
            Integer.class, batch.id().toString());
        assertEquals(1, payoutEntries, "the payout posting is made exactly once");
        assertTrue(ledgerService.findUnbalancedEntryRefs().isEmpty());

        ApiException second = assertThrows(ApiException.class, () ->
            payoutService.createPayoutAttempt(batch.id(),
                new com.ledgerflow.dto.Dtos.PayoutRequest(false), "k-pay-3").body());
        assertEquals(HttpStatus.CONFLICT, second.getStatus());

        var attempts = payoutService.listPayoutAttempts(batch.id());
        assertEquals(2, attempts.size(), "attempt history is preserved");
        assertEquals(List.of("FAILED", "SUCCEEDED"),
            attempts.stream().map(a -> a.status()).toList());
    }

    @Test
    void abandonedPayoutMarksBatchFailed() {
        UUID m = merchantId();
        capturedPayment(m, "REL-PAY-2", 10_000);
        SettlementResponse batch = settlementService.createSettlement(
            new CreateSettlementRequest(m, DAY.minusDays(2), DAY, null), "k-pay-stl-2").body();

        payoutService.createPayoutAttempt(batch.id(),
            new com.ledgerflow.dto.Dtos.PayoutRequest(true), "k-pay-ab-1").body();

        SettlementResponse abandoned = payoutService.abandonPayout(batch.id());
        assertEquals("FAILED", abandoned.status(), "SettlementStatus.FAILED is actually used");

        ApiException retry = assertThrows(ApiException.class, () ->
            payoutService.createPayoutAttempt(batch.id(),
                new com.ledgerflow.dto.Dtos.PayoutRequest(false), "k-pay-ab-2").body());
        assertEquals(HttpStatus.CONFLICT, retry.getStatus(), "a FAILED batch accepts no more attempts");
        assertEquals(1, payoutService.listPayoutAttempts(batch.id()).size());
    }

    // ------------------------------------------- approval persistence
    @Test
    void aboveThresholdRefundApprovalPersistsAndReplays() {
        UUID tenantId = TenantContextHolder.DEFAULT_TENANT_ID;
        UUID m = merchantId();
        PaymentResponse p = capturedPayment(m, "REL-APPR-1", 1_000_000);
        String key = "k-big-ref-" + p.id();

        // 600,000 > the 500,000 threshold: 202 with an approval id.
        ApiException accepted = assertThrows(ApiException.class, () ->
            paymentService.refund(p.id(), new PaymentActionRequest(600_000L, false), key).body());
        assertEquals(HttpStatus.ACCEPTED, accepted.getStatus());

        // The approval must SURVIVE the 202 (Phase 1 lost it to rollback).
        UUID managerId = createUserInTenant(tenantId, "OPERATIONS_MANAGER");
        authenticate(managerId, tenantId, "OPERATIONS_MANAGER");
        var pending = adjustmentService.listRefundApprovals(tenantId, "PENDING");
        var approval = pending.stream()
            .filter(a -> a.paymentId().equals(p.id()))
            .findFirst().orElseThrow(() -> new AssertionError("approval was not persisted"));
        assertEquals(600_000, approval.amountPaise());

        PaymentResponse executed = adjustmentService.approveRefund(tenantId, approval.id(), "ok");
        assertEquals("PARTIALLY_REFUNDED", executed.status());
        assertEquals(600_000, executed.refundedPaise());

        // Retrying the ORIGINAL key replays the executed refund.
        long journalsBefore = journalCount();
        var replayed = paymentService.refund(p.id(), new PaymentActionRequest(600_000L, false), key);
        assertTrue(replayed.replayed(), "the approved refund completes the original key");
        assertEquals(200, replayed.httpStatus());
        assertEquals(600_000, replayed.body().refundedPaise());
        assertEquals(journalsBefore, journalCount(), "replay posts nothing");
    }

    // ------------------------------------------------- LF-003 regression
    /**
     * LF-003: a failed request must not poison its idempotency key.
     * Capture before authorize fails 409; after authorizing, the same
     * key + body must execute (previously 409 IDEMPOTENCY_IN_PROGRESS
     * until the 10-minute lease expired).
     */
    @Test
    void failedCaptureDoesNotPoisonIdempotencyKey() {
        UUID m = merchantId();
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(m, "REL-LF003-1", 10_000, "INR"), "k-lf003-create").body();

        assertThrows(IllegalStateException.class, () ->
            paymentService.capture(p.id(), new PaymentActionRequest(null, false), "k-lf003-cap").body(),
            "capture before authorize is an invalid transition");

        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "k-lf003-auth").body();
        PaymentResponse captured = paymentService.capture(
            p.id(), new PaymentActionRequest(null, false), "k-lf003-cap").body();
        assertEquals("CAPTURED", captured.status(),
            "retry with the same key after a failure must execute, not 409 IN_PROGRESS");
    }

    /**
     * LF-003: a key from a failed request reused with a different body
     * is a fresh claim, not IDEMPOTENCY_MISMATCH.
     */
    @Test
    void failedKeyReusedWithDifferentBodyIsNotMismatch() {
        UUID m = merchantId();
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(m, "REL-LF003-2", 10_000, "INR"), "k-lf003b-create").body();

        assertThrows(IllegalStateException.class, () ->
            paymentService.capture(p.id(), new PaymentActionRequest(10_000L, false), "k-lf003b-cap").body());

        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "k-lf003b-auth").body();
        PaymentResponse captured = paymentService.capture(
            p.id(), new PaymentActionRequest(5_000L, false), "k-lf003b-cap").body();
        assertEquals("CAPTURED", captured.status());
        assertEquals(5_000, captured.capturedPaise(),
            "the failed claim was released, so the new body executes");
    }

    /**
     * LF-003: retrying an above-threshold refund with the same key
     * returns 202 with the SAME approval id (previously 409
     * IDEMPOTENCY_IN_PROGRESS), and creates no second approval.
     */
    @Test
    void aboveThresholdRefundRetrySameKeyReturns202SameApproval() {
        UUID m = merchantId();
        PaymentResponse p = capturedPayment(m, "REL-LF003-3", 1_000_000);
        String key = "k-lf003-big-ref-" + p.id();

        ApiException first = assertThrows(ApiException.class, () ->
            paymentService.refund(p.id(), new PaymentActionRequest(600_000L, false), key).body());
        assertEquals(HttpStatus.ACCEPTED, first.getStatus());

        ApiException retry = assertThrows(ApiException.class, () ->
            paymentService.refund(p.id(), new PaymentActionRequest(600_000L, false), key).body());
        assertEquals(HttpStatus.ACCEPTED, retry.getStatus(),
            "same-key retry of a pending approval refund is 202, not 409");
        assertEquals(first.getMessage(), retry.getMessage(),
            "the retry names the same approval id");

        Integer approvals = jdbc.queryForObject(
            "SELECT count(*) FROM refund_approvals WHERE payment_id = ? AND status = 'PENDING'",
            Integer.class, p.id());
        assertEquals(1, approvals, "exactly one pending approval exists");
    }
}
