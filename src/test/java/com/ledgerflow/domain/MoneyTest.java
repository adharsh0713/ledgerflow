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

    @Test
    void formatIsHumanReadable() {
        assertEquals("Rs 100.00", Money.format(10_000));
        assertEquals("Rs 98.00", Money.format(9_800));
    }

    /**
     * Split-refund rounding (Phase 2, docs/ACCOUNTING_POLICY.md): the fee
     * reversal is computed per refund call at 2% half-up, NOT on the
     * refunded total. Two 25-paise refunds reverse 1 paise of fee each
     * (2 total), while fee-on-total(50) would be 1. This divergence is
     * the defined policy, not a bug: each refund is priced on its own.
     */
    @Test
    void splitRefundFeeReversalIsPerCallNotOnTotal() {
        assertEquals(1, Money.feeRefundFor(25));
        assertEquals(2, Money.feeRefundFor(25) + Money.feeRefundFor(25));
        assertEquals(1, Money.feeFor(50));
    }
}
