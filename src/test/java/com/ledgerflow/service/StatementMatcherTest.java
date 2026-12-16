package com.ledgerflow.service;

import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.PaymentStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class StatementMatcherTest {

    private Payment payment(String ref, long capturedPaise, String capturedAt) {
        Payment p = new Payment();
        p.setMerchantReference(ref);
        p.setCapturedPaise(capturedPaise);
        p.setStatus(PaymentStatus.CAPTURED);
        p.setCapturedAt(Instant.parse(capturedAt));
        return p;
    }

    @Test
    void exactMatch() {
        var d = StatementMatcher.match(
            List.of(payment("PAY-001", 10_000, "2026-12-03T10:00:00Z")),
            10_000, LocalDate.parse("2026-12-03"), 2);
        assertEquals(StatementMatcher.Outcome.MATCHED, d.outcome());
    }

    @Test
    void dateWithinToleranceStillMatches() {
        var d = StatementMatcher.match(
            List.of(payment("PAY-001", 10_000, "2026-12-03T10:00:00Z")),
            10_000, LocalDate.parse("2026-12-05"), 2);
        assertEquals(StatementMatcher.Outcome.MATCHED, d.outcome());
    }

    @Test
    void amountMismatchBecomesExceptionNotMatch() {
        var d = StatementMatcher.match(
            List.of(payment("PAY-001", 10_000, "2026-12-03T10:00:00Z")),
            9_999, LocalDate.parse("2026-12-03"), 2);
        assertEquals(StatementMatcher.Outcome.AMOUNT_MISMATCH, d.outcome());
    }

    @Test
    void dateOutsideToleranceIsDateMismatch() {
        var d = StatementMatcher.match(
            List.of(payment("PAY-001", 10_000, "2026-12-03T10:00:00Z")),
            10_000, LocalDate.parse("2026-12-10"), 2);
        assertEquals(StatementMatcher.Outcome.DATE_MISMATCH, d.outcome());
    }

    @Test
    void noInternalPaymentIsUnmatchedExternal() {
        var d = StatementMatcher.match(List.of(), 10_000, LocalDate.parse("2026-12-03"), 2);
        assertEquals(StatementMatcher.Outcome.UNMATCHED_EXTERNAL, d.outcome());
        assertNull(d.payment());
    }

    @Test
    void twoCandidatesAreAmbiguousAndNeverAutoMatched() {
        var d = StatementMatcher.match(
            List.of(payment("PAY-001", 10_000, "2026-12-03T10:00:00Z"),
                    payment("PAY-001", 10_000, "2026-12-03T11:00:00Z")),
            10_000, LocalDate.parse("2026-12-03"), 2);
        assertEquals(StatementMatcher.Outcome.AMBIGUOUS, d.outcome());
        assertNull(d.payment());
    }
}
