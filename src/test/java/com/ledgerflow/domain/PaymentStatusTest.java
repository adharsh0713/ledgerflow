package com.ledgerflow.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaymentStatusTest {

    @Test
    void happyPathTransitionsAreAllowed() {
        assertDoesNotThrow(() -> PaymentStatus.CREATED.checkTransitionTo(PaymentStatus.AUTHORIZED));
        assertDoesNotThrow(() -> PaymentStatus.AUTHORIZED.checkTransitionTo(PaymentStatus.CAPTURED));
        assertDoesNotThrow(() -> PaymentStatus.CAPTURED.checkTransitionTo(PaymentStatus.PARTIALLY_REFUNDED));
        assertDoesNotThrow(() -> PaymentStatus.PARTIALLY_REFUNDED.checkTransitionTo(PaymentStatus.REFUNDED));
        assertDoesNotThrow(() -> PaymentStatus.AUTHORIZED.checkTransitionTo(PaymentStatus.VOIDED));
    }

    @Test
    void invalidTransitionsAreRejected() {
        // Capture without authorisation, refund without capture, anything after REFUNDED.
        assertThrows(IllegalStateException.class,
            () -> PaymentStatus.CREATED.checkTransitionTo(PaymentStatus.CAPTURED));
        assertThrows(IllegalStateException.class,
            () -> PaymentStatus.CREATED.checkTransitionTo(PaymentStatus.REFUNDED));
        assertThrows(IllegalStateException.class,
            () -> PaymentStatus.REFUNDED.checkTransitionTo(PaymentStatus.CAPTURED));
        assertThrows(IllegalStateException.class,
            () -> PaymentStatus.VOIDED.checkTransitionTo(PaymentStatus.AUTHORIZED));
    }
}
