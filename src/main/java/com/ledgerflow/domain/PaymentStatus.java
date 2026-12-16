package com.ledgerflow.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * Payment lifecycle. See docs/TRANSACTION_LIFECYCLE.md.
 *
 * CREATED --authorize--> AUTHORIZED --capture--> CAPTURED --refund--> PARTIALLY_REFUNDED --refund--> REFUNDED
 *                              |
 *                              +--void--> VOIDED
 * CREATED --failed auth--> FAILED (terminal; a failed authorisation is never
 * presented as a successful payment)
 */
public enum PaymentStatus {
    CREATED, AUTHORIZED, CAPTURED, PARTIALLY_REFUNDED, REFUNDED, VOIDED, FAILED;

    /** Allowed transitions out of each state. Empty set = terminal. */
    public static Set<PaymentStatus> allowedFrom(PaymentStatus from) {
        return switch (from) {
            case CREATED -> EnumSet.of(AUTHORIZED, FAILED);
            case AUTHORIZED -> EnumSet.of(CAPTURED, VOIDED);
            case CAPTURED -> EnumSet.of(PARTIALLY_REFUNDED, REFUNDED);
            case PARTIALLY_REFUNDED -> EnumSet.of(PARTIALLY_REFUNDED, REFUNDED);
            case REFUNDED, VOIDED, FAILED -> EnumSet.noneOf(PaymentStatus.class);
        };
    }

    /** Throws IllegalStateException on an invalid transition. */
    public void checkTransitionTo(PaymentStatus to) {
        if (!allowedFrom(this).contains(to)) {
            throw new IllegalStateException(
                "Invalid payment transition: " + this + " -> " + to);
        }
    }
}
