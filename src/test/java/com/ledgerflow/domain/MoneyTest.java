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
}
