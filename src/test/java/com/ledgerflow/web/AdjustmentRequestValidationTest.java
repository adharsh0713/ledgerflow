package com.ledgerflow.web;

import com.ledgerflow.dto.AuthDtos.AdjustmentRequest;
import com.ledgerflow.dto.AuthDtos.ApiCredentialRequest;
import com.ledgerflow.dto.AuthDtos.AssignMerchantRequest;
import com.ledgerflow.dto.AuthDtos.SwitchWorkspaceRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression: UUID fields annotated @NotBlank made bean validation
 * throw, so POST /adjustments (and workspace switch, merchant assign,
 * API credential create) returned 500 for every valid request.
 */
class AdjustmentRequestValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void validRequestsPassValidation() {
        UUID id = UUID.randomUUID();
        assertTrue(validator.validate(
            new AdjustmentRequest(id, 100, "CREDIT_MERCHANT", "reason")).isEmpty());
        assertTrue(validator.validate(new SwitchWorkspaceRequest(id)).isEmpty());
        assertTrue(validator.validate(new AssignMerchantRequest(id)).isEmpty());
        assertTrue(validator.validate(
            new ApiCredentialRequest(id, "name", "payments.read")).isEmpty());
    }

    @Test
    void nullUuidIsAValidationErrorNotAnException() {
        assertEquals(1, validator.validate(
            new AdjustmentRequest(null, 100, "CREDIT_MERCHANT", "reason")).size());
    }
}
