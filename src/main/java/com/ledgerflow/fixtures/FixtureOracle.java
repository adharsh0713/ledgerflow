package com.ledgerflow.fixtures;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Independent test oracle (SYNTHETIC_DATA §5).
 *
 * <p>Every expected value here is computed from the PLANNED payment list
 * with plain integer-paise arithmetic written in this class. The oracle
 * never calls the production service layer, never calls
 * {@code com.ledgerflow.domain.Money}, and never reads the database: it is
 * a second, independent implementation of the documented rules
 * (docs/ACCOUNTING_POLICY.md, docs/RECONCILIATION_RULES.md), so agreement
 * between the oracle and the running app is evidence, not a tautology.
 * The fee rule is re-derived from the policy: 2% of the amount, rounded
 * half-up, i.e. {@code (amount * 2 + 50) / 100}.
 */
public final class FixtureOracle {

    private FixtureOracle() {}

    /** 2% fee, half-up — independent re-implementation of the frozen policy. */
    public static long feeFor(long amountPaise) {
        if (amountPaise < 0) {
            throw new IllegalArgumentException("amount must be >= 0, got " + amountPaise);
        }
        return (amountPaise * 2 + 50) / 100;
    }

    /** Per-call fee reversal: each refund call reverses 2% of that call (DEMO-007). */
    public static long feeReversedForRefunds(List<Long> refundAmountsPaise) {
        long total = 0;
        for (long refund : refundAmountsPaise) {
            total += feeFor(refund);
        }
        return total;
    }

    public record Totals(long capturedGrossPaise, long feePaise, long refundedPaise,
                         long feeReversedPaise, long netPayablePaise) {}

    /**
     * Totals over a merchant's (or tenant's) planned payments. Only captured
     * payments count: AUTHORIZED_ONLY and VOIDED never captured anything.
     * netPayable = gross - fee - (refunded - feeReversed).
     */
    public static Totals totalsFor(List<FixturePlan.PlannedPayment> payments) {
        long gross = 0, fee = 0, refunded = 0, feeReversed = 0;
        for (FixturePlan.PlannedPayment p : payments) {
            if (!p.captured()) {
                continue;
            }
            gross += p.amountPaise();
            fee += feeFor(p.amountPaise());
            refunded += p.refundPaise();
            feeReversed += feeFor(p.refundPaise());
        }
        return new Totals(gross, fee, refunded, feeReversed,
            gross - fee - (refunded - feeReversed));
    }

    /**
     * Settlement totals: only CAPTURED and PARTIALLY_REFUNDED payments are
     * eligible (a FULL_REFUND payment is REFUNDED and excluded). The
     * {@code refundedPaise} field is the NET refund (refunded minus fee
     * reversed), matching the settlement batch's refund column.
     */
    public static Totals settlementTotalsFor(List<FixturePlan.PlannedPayment> payments) {
        List<FixturePlan.PlannedPayment> eligible = payments.stream()
            .filter(p -> p.outcome() == FixturePlan.PaymentOutcome.CAPTURED
                || p.outcome() == FixturePlan.PaymentOutcome.PARTIAL_REFUND)
            .toList();
        Totals t = totalsFor(eligible);
        return new Totals(t.capturedGrossPaise(), t.feePaise(),
            t.refundedPaise() - t.feeReversedPaise(), t.feeReversedPaise(),
            t.netPayablePaise());
    }

    public record ImportExpectation(int matchedCount, int exceptionCount,
                                    Map<String, Integer> exceptionsByType) {}

    /**
     * Expected outcome of importing {@code rows} against the payments that
     * exist in the tenant at import time, re-implementing the documented
     * matching rules (RECONCILIATION_RULES.md) independently:
     * no candidate → UNMATCHED_EXTERNAL; several candidates → AMBIGUOUS;
     * amount differs → AMOUNT_MISMATCH; value date more than
     * {@code toleranceDays} from the capture date → DATE_MISMATCH; a second
     * row in the same file matching an already-matched payment → AMBIGUOUS.
     * The completion scan then adds UNMATCHED_INTERNAL for every
     * CAPTURED/PARTIALLY_REFUNDED payment whose reference is absent from
     * the file and whose capture date falls in
     * [minValueDate - tolerance, maxValueDate + tolerance].
     *
     * @param existing payments in the tenant at import time; their capture
     *                 date is the plan's effective business date
     * @param rows statement rows to import
     * @param businessDate capture date of the existing payments (and the
     *                 base for row value dates: valueDate = businessDate + offset)
     */
    public static ImportExpectation expectedImport(
            List<FixturePlan.PlannedPayment> existing,
            List<FixturePlan.PlannedStatementRow> rows,
            LocalDate businessDate, int toleranceDays) {
        Map<String, List<FixturePlan.PlannedPayment>> byRef = new HashMap<>();
        for (FixturePlan.PlannedPayment p : existing) {
            byRef.computeIfAbsent(p.ref(), k -> new ArrayList<>()).add(p);
        }
        Map<String, Integer> byType = new LinkedHashMap<>();
        int matched = 0;
        List<String> matchedRefs = new ArrayList<>();
        List<LocalDate> valueDates = new ArrayList<>();
        for (FixturePlan.PlannedStatementRow row : rows) {
            LocalDate valueDate = businessDate.plusDays(row.valueDateOffsetDays());
            valueDates.add(valueDate);
            String outcome = matchOne(byRef.getOrDefault(row.paymentRef(), List.of()),
                row.amountPaise(), valueDate, businessDate, toleranceDays, matchedRefs);
            if ("MATCHED".equals(outcome)) {
                matched++;
                matchedRefs.add(row.paymentRef());
            } else {
                byType.merge(outcome, 1, Integer::sum);
            }
        }
        // Completion scan: unmatched internal payments in the date window.
        LocalDate minDate = valueDates.stream().min(LocalDate::compareTo).orElseThrow();
        LocalDate maxDate = valueDates.stream().max(LocalDate::compareTo).orElseThrow();
        List<String> importedRefs = rows.stream().map(FixturePlan.PlannedStatementRow::paymentRef).toList();
        for (FixturePlan.PlannedPayment p : existing) {
            boolean scannable = p.outcome() == FixturePlan.PaymentOutcome.CAPTURED
                || p.outcome() == FixturePlan.PaymentOutcome.PARTIAL_REFUND;
            if (!scannable || importedRefs.contains(p.ref())) {
                continue;
            }
            if (!businessDate.isBefore(minDate.minusDays(toleranceDays))
                    && !businessDate.isAfter(maxDate.plusDays(toleranceDays))) {
                byType.merge("UNMATCHED_INTERNAL", 1, Integer::sum);
            }
        }
        int exceptions = byType.values().stream().mapToInt(Integer::intValue).sum();
        return new ImportExpectation(matched, exceptions, byType);
    }

    private static String matchOne(List<FixturePlan.PlannedPayment> candidates, long amountPaise,
                                   LocalDate valueDate, LocalDate capturedDate,
                                   int toleranceDays, List<String> alreadyMatchedRefs) {
        if (candidates.isEmpty()) {
            return "UNMATCHED_EXTERNAL";
        }
        if (candidates.size() > 1) {
            return "AMBIGUOUS";
        }
        FixturePlan.PlannedPayment payment = candidates.get(0);
        if (payment.amountPaise() != amountPaise) {
            return "AMOUNT_MISMATCH";
        }
        long days = Math.abs(valueDate.toEpochDay() - capturedDate.toEpochDay());
        if (days > toleranceDays) {
            return "DATE_MISMATCH";
        }
        if (alreadyMatchedRefs.contains(payment.ref())) {
            return "AMBIGUOUS";
        }
        return "MATCHED";
    }
}
