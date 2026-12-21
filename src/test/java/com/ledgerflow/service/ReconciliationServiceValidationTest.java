package com.ledgerflow.service;

import com.ledgerflow.exception.ApiException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CSV validation is pure logic: it runs without a database.
 * (The service is constructed with null repositories because
 * parseAndValidate never touches them.)
 */
class ReconciliationServiceValidationTest {

    private final ReconciliationService service =
        new ReconciliationService(null, null, null, null, null, null, 2, null, null, null, null, null, null, null);

    private byte[] csv(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void cleanFileParses() {
        var rows = service.parseAndValidate(csv(
            "statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "STMT-1,PAY-001,10000,INR,2026-12-03\n"));
        assertEquals(1, rows.size());
        assertEquals("PAY-001", rows.get(0).paymentRef());
        assertEquals(10_000, rows.get(0).amountPaise());
    }

    @Test
    void wrongHeaderIsRejectedWithActionableError() {
        ApiException ex = assertThrows(ApiException.class, () -> service.parseAndValidate(csv(
            "ref,payment,amount,currency,date\nSTMT-1,PAY-001,10000,INR,2026-12-03\n")));
        assertTrue(ex.getMessage().contains("Invalid header"));
    }

    @Test
    void nonIntegerAmountIsRejectedWithLineNumber() {
        ApiException ex = assertThrows(ApiException.class, () -> service.parseAndValidate(csv(
            "statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "STMT-1,PAY-001,100.50,INR,2026-12-03\n")));
        assertTrue(ex.getMessage().contains("line 2"));
        assertTrue(ex.getMessage().contains("amount_paise"));
    }

    @Test
    void badDateIsRejectedWithLineNumber() {
        ApiException ex = assertThrows(ApiException.class, () -> service.parseAndValidate(csv(
            "statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "STMT-1,PAY-001,10000,INR,03-12-2026\n")));
        assertTrue(ex.getMessage().contains("line 2"));
    }

    @Test
    void duplicateStatementRefIsRejected() {
        ApiException ex = assertThrows(ApiException.class, () -> service.parseAndValidate(csv(
            "statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "STMT-1,PAY-001,10000,INR,2026-12-03\n"
            + "STMT-1,PAY-002,25000,INR,2026-12-03\n")));
        assertTrue(ex.getMessage().contains("duplicate statement_ref"));
    }

    @Test
    void emptyFileIsRejected() {
        assertThrows(ApiException.class, () -> service.parseAndValidate(csv("")));
    }
}
