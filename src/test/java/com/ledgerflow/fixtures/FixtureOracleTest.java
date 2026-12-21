package com.ledgerflow.fixtures;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Independent test oracle (Phase 4, SYNTHETIC_DATA §5).
 *
 * The oracle recomputes expected money from a PLANNED payment list with its
 * own integer-paise arithmetic. It never calls the production service layer
 * and never calls {@code Money}: the 2% half-up fee is re-derived here as
 * {@code (amount * 2 + 50) / 100} from the accounting policy in
 * docs/ACCOUNTING_POLICY.md, so a bug in the production fee code cannot
 * make the oracle agree with it. The literals below are hand-computed.
 */
class FixtureOracleTest {

    @Test
    void demoAcmeMerchantTotalsAreHandVerified() {
        // PAY-DEMO-001/002/003: 10000 + 25000 + 50000 captured, no refunds.
        // Fees: 200 + 500 + 1000 = 1700. Net: 85000 - 1700 = 83300.
        List<FixturePlan.PlannedPayment> payments = List.of(
            new FixturePlan.PlannedPayment("PAY-DEMO-001", 10_000, FixturePlan.PaymentOutcome.CAPTURED, 0),
            new FixturePlan.PlannedPayment("PAY-DEMO-002", 25_000, FixturePlan.PaymentOutcome.CAPTURED, 0),
            new FixturePlan.PlannedPayment("PAY-DEMO-003", 50_000, FixturePlan.PaymentOutcome.CAPTURED, 0));
        FixtureOracle.Totals totals = FixtureOracle.totalsFor(payments);
        assertEquals(85_000, totals.capturedGrossPaise());
        assertEquals(1_700, totals.feePaise());
        assertEquals(0, totals.refundedPaise());
        assertEquals(0, totals.feeReversedPaise());
        assertEquals(83_300, totals.netPayablePaise());
    }

    @Test
    void feeIsTwoPercentHalfUp() {
        // Hand-computed: 2% of 10000 = 200; of 25 = 0.5 -> 1 (half-up);
        // of 50 = 1; of 9999 = 199.98 -> 200.
        assertEquals(200, FixtureOracle.feeFor(10_000));
        assertEquals(1, FixtureOracle.feeFor(25));
        assertEquals(1, FixtureOracle.feeFor(50));
        assertEquals(200, FixtureOracle.feeFor(9_999));
        assertEquals(0, FixtureOracle.feeFor(0));
    }

    @Test
    void splitRefundFeeReversalFollowsPerCallRounding() {
        // DEMO-007 / ACCOUNTING_POLICY: per-call 2% half-up. Two 25-paise
        // refunds reverse fee 1 each (2 total); fee-on-total(50) would be 1.
        // The oracle must reproduce the per-call rule, not fee-on-total.
        List<FixturePlan.PlannedPayment> payments = List.of(
            new FixturePlan.PlannedPayment("PAY-SPLIT-001", 10_000,
                FixturePlan.PaymentOutcome.PARTIAL_REFUND, 50));
        FixtureOracle.Totals totals = FixtureOracle.totalsFor(payments);
        assertEquals(10_000, totals.capturedGrossPaise());
        assertEquals(200, totals.feePaise());
        assertEquals(50, totals.refundedPaise());
        // A single 50-paise refund reverses feeFor(50) = 1.
        assertEquals(1, totals.feeReversedPaise());
        assertEquals(10_000 - 200 - (50 - 1), totals.netPayablePaise());
        // And two separate 25-paise refund calls reverse 1 + 1 = 2.
        assertEquals(2, FixtureOracle.feeReversedForRefunds(List.of(25L, 25L)));
    }

    @Test
    void fullRefundLeavesZeroPayable() {
        List<FixturePlan.PlannedPayment> payments = List.of(
            new FixturePlan.PlannedPayment("PAY-FULL-001", 20_000,
                FixturePlan.PaymentOutcome.FULL_REFUND, 20_000));
        FixtureOracle.Totals totals = FixtureOracle.totalsFor(payments);
        assertEquals(20_000, totals.capturedGrossPaise());
        assertEquals(400, totals.feePaise());
        assertEquals(20_000, totals.refundedPaise());
        assertEquals(400, totals.feeReversedPaise());
        assertEquals(0, totals.netPayablePaise());
    }

    @Test
    void partialRefundSettlementTotalsAreHandVerified() {
        // Northwind: 40000 captured + 60000 captured with a 10000 refund.
        // Fees 800 + 1200 = 2000. Refund net 10000 - feeFor(10000)=200 -> 9800.
        // Settlement net 100000 - 2000 - 9800 = 88200.
        List<FixturePlan.PlannedPayment> payments = List.of(
            new FixturePlan.PlannedPayment("PAY-NW-001", 40_000, FixturePlan.PaymentOutcome.CAPTURED, 0),
            new FixturePlan.PlannedPayment("PAY-NW-002", 60_000, FixturePlan.PaymentOutcome.PARTIAL_REFUND, 10_000));
        FixtureOracle.Totals totals = FixtureOracle.settlementTotalsFor(payments);
        assertEquals(100_000, totals.capturedGrossPaise());
        assertEquals(2_000, totals.feePaise());
        assertEquals(9_800, totals.refundedPaise());
        assertEquals(88_200, totals.netPayablePaise());
    }

    @Test
    void oracleNeverCountsUncapturedPayments() {
        List<FixturePlan.PlannedPayment> payments = List.of(
            new FixturePlan.PlannedPayment("PAY-AUTH-001", 5_000, FixturePlan.PaymentOutcome.AUTHORIZED_ONLY, 0),
            new FixturePlan.PlannedPayment("PAY-VOID-001", 9_000, FixturePlan.PaymentOutcome.VOIDED, 0),
            new FixturePlan.PlannedPayment("PAY-CAP-001", 12_000, FixturePlan.PaymentOutcome.CAPTURED, 0));
        FixtureOracle.Totals totals = FixtureOracle.totalsFor(payments);
        assertEquals(12_000, totals.capturedGrossPaise());
        assertEquals(240, totals.feePaise());
        assertEquals(11_760, totals.netPayablePaise());
    }
}
