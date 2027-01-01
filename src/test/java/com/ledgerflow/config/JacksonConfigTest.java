package com.ledgerflow.config;

import com.ledgerflow.dto.AuthDtos.AdjustmentRequest;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Audit LF-005: non-integer money must fail deserialization (mapped to
 * 400 by GlobalExceptionHandler), never silently truncate/coerce.
 * Before the fix, 100.5 created a 100-paise payment and "5000" was
 * accepted as 5000.
 */
class JacksonConfigTest {

    private final ObjectMapper mapper = strictMapper();

    private static ObjectMapper strictMapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        new JacksonConfig().strictIntegerCoercion().customize(builder);
        return builder.build();
    }

    @Test
    void floatAmountOnCreateIsRejected() {
        String json = "{\"merchantId\":\"" + UUID.randomUUID()
            + "\",\"merchantReference\":\"R1\",\"amountPaise\":100.5,\"currency\":\"INR\"}";
        assertThrows(JacksonException.class,
            () -> mapper.readValue(json, CreatePaymentRequest.class));
    }

    @Test
    void stringAmountOnCreateIsRejected() {
        String json = "{\"merchantId\":\"" + UUID.randomUUID()
            + "\",\"merchantReference\":\"R1\",\"amountPaise\":\"5000\",\"currency\":\"INR\"}";
        assertThrows(JacksonException.class,
            () -> mapper.readValue(json, CreatePaymentRequest.class));
    }

    @Test
    void floatAndStringAmountsOnCaptureRefundAreRejected() {
        assertThrows(JacksonException.class,
            () -> mapper.readValue("{\"amountPaise\":100.9}", PaymentActionRequest.class));
        assertThrows(JacksonException.class,
            () -> mapper.readValue("{\"amountPaise\":\"5000\"}", PaymentActionRequest.class));
    }

    @Test
    void floatAndStringAmountsOnAdjustmentAreRejected() {
        String base = "{\"merchantId\":\"" + UUID.randomUUID() + "\",\"amountPaise\":";
        String tail = ",\"direction\":\"CREDIT_MERCHANT\",\"reason\":\"fix\"}";
        assertThrows(JacksonException.class,
            () -> mapper.readValue(base + "7500.9" + tail, AdjustmentRequest.class));
        assertThrows(JacksonException.class,
            () -> mapper.readValue(base + "\"7500\"" + tail, AdjustmentRequest.class));
    }

    @Test
    void integerAmountsAndOmittedAmountStillParse() {
        PaymentActionRequest explicit =
            mapper.readValue("{\"amountPaise\":5000}", PaymentActionRequest.class);
        assertEquals(5000L, explicit.amountPaise());
        PaymentActionRequest omitted =
            mapper.readValue("{}", PaymentActionRequest.class);
        assertNull(omitted.amountPaise());
        CreatePaymentRequest created = mapper.readValue(
            "{\"merchantId\":\"" + UUID.randomUUID()
                + "\",\"merchantReference\":\"R1\",\"amountPaise\":10000,\"currency\":\"INR\"}",
            CreatePaymentRequest.class);
        assertEquals(10_000L, created.amountPaise());
    }
}
