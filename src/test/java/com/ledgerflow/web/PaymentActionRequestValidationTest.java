package com.ledgerflow.web;

import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Audit LF-002: an explicit amountPaise of -1 (or 0) on capture/refund
 * must be a validation error. Before the fix the DTO had no @Min, so
 * -1 reached the service indistinguishable from "amount omitted" and
 * executed the full capture/refund. Omitted (null) still means full.
 */
class PaymentActionRequestValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void negativeAndZeroExplicitAmountsAreValidationErrors() {
        assertEquals(1, validator.validate(new PaymentActionRequest(-1L, false)).size());
        assertEquals(1, validator.validate(new PaymentActionRequest(-2L, false)).size());
        assertEquals(1, validator.validate(new PaymentActionRequest(0L, false)).size());
    }

    @Test
    void omittedAndPositiveAmountsPass() {
        assertTrue(validator.validate(new PaymentActionRequest(null, false)).isEmpty());
        assertTrue(validator.validate(new PaymentActionRequest(1L, false)).isEmpty());
    }
}
