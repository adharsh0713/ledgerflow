package com.ledgerflow.service;

import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.ReconciliationStatus;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Pure, deterministic matching policy - no DB access, so it is unit-testable.
 * See docs/RECONCILIATION_RULES.md and ADR 0003.
 *
 * A statement row matches an internal payment only when ALL of these hold:
 *   1. exactly ONE internal payment carries the row's payment_ref;
 *   2. the statement amount equals the payment's captured amount (paise);
 *   3. the statement value_date is within +/- toleranceDays of the capture date.
 * Anything else becomes an exception, never a silent match.
 */
public final class StatementMatcher {

    public enum Outcome { MATCHED, AMOUNT_MISMATCH, DATE_MISMATCH, UNMATCHED_EXTERNAL, AMBIGUOUS }

    public record Decision(Outcome outcome, Payment payment, String note) {}

    private StatementMatcher() {}

    public static Decision match(List<Payment> candidates, long amountPaise,
                                 LocalDate valueDate, int toleranceDays) {
        if (candidates == null || candidates.isEmpty()) {
            return new Decision(Outcome.UNMATCHED_EXTERNAL, null,
                "No internal payment carries this reference");
        }
        if (candidates.size() > 1) {
            return new Decision(Outcome.AMBIGUOUS, null,
                candidates.size() + " internal payments carry this reference; human review required");
        }
        Payment payment = candidates.get(0);
        if (payment.getCapturedPaise() != amountPaise) {
            return new Decision(Outcome.AMOUNT_MISMATCH, payment,
                "Statement amount " + amountPaise + " paise != captured "
                    + payment.getCapturedPaise() + " paise");
        }
        LocalDate capturedDate = payment.getCapturedAt() == null
            ? null : payment.getCapturedAt().atZone(java.time.ZoneOffset.UTC).toLocalDate();
        if (capturedDate != null
                && Math.abs(ChronoUnit.DAYS.between(capturedDate, valueDate)) > toleranceDays) {
            return new Decision(Outcome.DATE_MISMATCH, payment,
                "Value date " + valueDate + " is more than " + toleranceDays
                    + " days from capture date " + capturedDate);
        }
        return new Decision(Outcome.MATCHED, payment, "Exact match on reference, amount and date");
    }

    public static ReconciliationStatus toStatus(Outcome outcome) {
        return switch (outcome) {
            case MATCHED -> ReconciliationStatus.MATCHED;
            case AMOUNT_MISMATCH -> ReconciliationStatus.AMOUNT_MISMATCH;
            case DATE_MISMATCH -> ReconciliationStatus.DATE_MISMATCH;
            case UNMATCHED_EXTERNAL -> ReconciliationStatus.UNMATCHED_EXTERNAL;
            case AMBIGUOUS -> ReconciliationStatus.AMBIGUOUS;
        };
    }
}
