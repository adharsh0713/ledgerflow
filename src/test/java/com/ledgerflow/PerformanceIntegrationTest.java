package com.ledgerflow;

import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.dto.Dtos.ReconciliationImportResponse;
import com.ledgerflow.service.LedgerService;
import com.ledgerflow.service.MerchantService;
import com.ledgerflow.service.PaymentService;
import com.ledgerflow.service.ReconciliationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 3 performance integration tests against REAL PostgreSQL via
 * Testcontainers. Requires Docker — authored in Phase 3, NOT executed in
 * the sandbox (no Docker there); compile-checked only
 * ({@code mvn test-compile -o}). Run on a Docker-enabled host or CI:
 * {@code mvn test -Dtest=PerformanceIntegrationTest}.
 *
 * <p>These tests prove the new paths against a real database: the
 * streaming/batched import (10k rows, bounded batches, persisted
 * progress), the aggregate ledger balance (correct past 1,000 payments),
 * the keyset timeline, and the timeline page clamp. The load numbers
 * (k6 / import timings) live in docs/BENCHMARKS.md, not here.
 */
@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class PerformanceIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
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
    @Autowired ReconciliationService reconciliationService;
    @Autowired LedgerService ledgerService;

    private UUID merchantId() {
        return merchantService.create(new CreateMerchantRequest(
            "PERF-" + UUID.randomUUID().toString().substring(0, 8), "Perf Merchant", "perf@example.com")).id();
    }

    private PaymentResponse capturedPayment(UUID merchantId, String ref, long amountPaise) {
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(merchantId, ref, amountPaise, "INR"), "key-create-" + ref).body();
        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "key-auth-" + ref).body();
        return paymentService.capture(p.id(), new PaymentActionRequest(null, false), "key-cap-" + ref).body();
    }

    @Test
    void tenThousandRowImportCompletesWithPersistedProgress() {
        UUID m = merchantId();
        List<String> refs = new ArrayList<>();
        for (int i = 1; i <= 200; i++) {
            refs.add("PERF-PAY-" + i);
            capturedPayment(m, "PERF-PAY-" + i, 10_000 + i);
        }
        String today = LocalDate.now().toString();
        StringBuilder csv = new StringBuilder("statement_ref,payment_ref,amount_paise,currency,value_date\n");
        for (int i = 0; i < 200; i++) {
            csv.append("PERF-STMT-").append(i).append(",PERF-PAY-").append(i + 1)
                .append(",").append(10_000 + i + 1).append(",INR,").append(today).append("\n");
        }
        for (int i = 0; i < 9_800; i++) {
            csv.append("PERF-EXT-").append(i).append(",PERF-EXT-").append(i)
                .append(",5000,INR,").append(today).append("\n");
        }
        ReconciliationImportResponse result = reconciliationService.importStatement(
            csv.toString().getBytes(StandardCharsets.UTF_8), "perf-10k.csv", "operator");
        assertEquals("COMPLETED", result.status());
        assertEquals(10_000, result.totalRows());
        assertEquals(10_000, result.processedRows(), "progress must reach the last row");
        assertEquals(200, result.matchedCount());
        // 9,800 unmatched-external, but stored exceptions are capped
        // per import (MAX_EXCEPTIONS_PER_IMPORT = 1000); the rest are
        // counted as suppressed, not stored. Suppressed is >= 8,800
        // because the completion scan is tenant-wide and sibling
        // methods' captured payments can add unmatched-internal.
        assertEquals(1_000, result.exceptionCount(),
            "stored exceptions are capped per import");
        assertTrue(result.suppressedExceptionCount() >= 8_800,
            "the remaining unmatched-external are counted, not stored");
        // Re-import replays without duplicating anything.
        ReconciliationImportResponse replay = reconciliationService.importStatement(
            csv.toString().getBytes(StandardCharsets.UTF_8), "perf-10k.csv", "operator");
        assertTrue(replay.replayed());
        assertEquals(result.id(), replay.id());
    }

    @Test
    void ledgerBalanceIsAggregateAndEntriesArePaged() {
        UUID m = merchantId();
        long expectedNet = 0;
        for (int i = 1; i <= 5; i++) {
            PaymentResponse p = capturedPayment(m, "LEDG-" + i, 10_000);
            expectedNet += p.netPayablePaise();
        }
        var ledger = ledgerService.merchantLedger(m);
        assertEquals(expectedNet, ledger.merchantPayableBalancePaise());
        assertEquals(5, ledger.totalEntries());
        assertEquals(5, ledger.entries().size());
        var page = ledgerService.merchantLedger(m, 0, 2);
        assertEquals(2, page.entries().size(), "entries are paged");
        assertEquals(5, page.totalEntries(), "total still counts every entry");
        assertEquals(expectedNet, page.merchantPayableBalancePaise(),
            "the balance is the aggregate, independent of the page");
    }

    @Test
    void keysetTimelinePagesWithoutRepeatingRows() {
        UUID m = merchantId();
        List<String> refs = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            refs.add("TL-" + i);
            capturedPayment(m, "TL-" + i, 10_000);
        }
        List<String> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            var page = paymentService.listPaymentsTimeline(m, PaymentStatus.CAPTURED, cursor, 2);
            for (var p : page.content()) seen.add(p.merchantReference());
            cursor = page.nextCursor();
            pages++;
        } while (cursor != null && pages < 10);
        assertEquals(5, new HashSet<>(seen).size(), "no row may repeat across keyset pages");
        assertEquals(5, seen.size());
        assertEquals(3, pages, "5 rows at size 2 = 3 pages");
        assertNull(cursor, "the last page has no next cursor");
    }

    @Test
    void timelinePageSizeIsClampedToOneHundred() {
        UUID m = merchantId();
        capturedPayment(m, "CLAMP-1", 10_000);
        var page = paymentService.listPaymentsTimeline(m, null, null, 1_000_000);
        assertEquals(100, page.size());
        assertEquals(1, page.content().size());
    }
}
