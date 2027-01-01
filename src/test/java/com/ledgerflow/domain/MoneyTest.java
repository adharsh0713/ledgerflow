package com.ledgerflow.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Unit tests for the money rules: integer paise, 2% fee, half-up rounding. */
class MoneyTest {

    @Test
    void feeForHundredRupeesIsTwoRupees() {
        // The worked example from docs/ACCOUNTING_POLICY.md
        assertEquals(200, Money.feeFor(10_000));
        assertEquals(9_800, Money.netPayableFor(10_000));
    }

    @Test
    void feeRoundsHalfUpToThePaise() {
        assertEquals(1, Money.feeFor(25));   // 0.5 paise -> 1
        assertEquals(0, Money.feeFor(24));   // 0.48 paise -> 0
        assertEquals(500, Money.feeFor(25_000));
    }

    @Test
    void feeForZeroIsZero() {
        assertEquals(0, Money.feeFor(0));
    }

    @Test
    void negativeAmountIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> Money.feeFor(-1));
    }

    /**
     * Fee overflow guard (Phase 5): a single amount is capped at
     * MAX_AMOUNT_PAISE (Rs 10 crore). The boundary itself is accepted
     * and its fee is exact; one paise above it is rejected, so
     * feeFor can never overflow a long.
     */
    @Test
    void amountAtBoundIsAcceptedAndItsFeeIsExact() {
        assertEquals(10_000_000_000L, Money.MAX_AMOUNT_PAISE);
        assertEquals(200_000_000L, Money.feeFor(Money.MAX_AMOUNT_PAISE));
        assertEquals(9_800_000_000L, Money.netPayableFor(Money.MAX_AMOUNT_PAISE));
    }

    @Test
    void amountAboveBoundIsRejected() {
        assertThrows(IllegalArgumentException.class,
            () -> Money.feeFor(Money.MAX_AMOUNT_PAISE + 1));
        assertThrows(IllegalArgumentException.class,
            () -> Money.feeFor(Long.MAX_VALUE));
        assertThrows(IllegalArgumentException.class,
            () -> Money.checkAmount(Money.MAX_AMOUNT_PAISE + 1));
    }

    @Test
    void formatIsHumanReadable() {
        assertEquals("Rs 100.00", Money.format(10_000));
        assertEquals("Rs 98.00", Money.format(9_800));
    }

    /**
     * Split-refund rounding (audit LF-006, docs/ACCOUNTING_POLICY.md):
     * each refund call reverses the increase in the CUMULATIVE fee
     * refund, so split refunds reverse the same total as one refund
     * of the same sum. Two 25-paise refunds reverse 1 then 0 (total 1
     * = feeFor(50)); pricing each slice on its own reversed 1 + 1 = 2
     * and stranded a 1-paise merchant-payable residual.
     */
    @Test
    void splitRefundFeeReversalIsCumulativeAware() {
        assertEquals(1, Money.feeRefundForSlice(0, 25));
        assertEquals(0, Money.feeRefundForSlice(25, 25));
        assertEquals(Money.feeFor(50),
            Money.feeRefundForSlice(0, 25) + Money.feeRefundForSlice(25, 25));
        // A single full refund reverses the whole fee, as before.
        assertEquals(200, Money.feeRefundForSlice(0, 10_000));
        // Slices of a larger refund sum to fee-on-total.
        long total = Money.feeRefundForSlice(0, 2_500)
            + Money.feeRefundForSlice(2_500, 2_500)
            + Money.feeRefundForSlice(5_000, 5_000);
        assertEquals(Money.feeRefundFor(10_000), total);
    }
}
