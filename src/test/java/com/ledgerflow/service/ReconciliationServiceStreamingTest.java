package com.ledgerflow.service;

import com.ledgerflow.exception.ApiException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 3: the streaming parser reads line by line (an InputStream, never
 * a whole-file String) with the same validation semantics as the old
 * whole-file parse, and parse-error text is capped.
 * (The service is constructed with null repositories because
 * parseAndValidate never touches them.)
 */
class ReconciliationServiceStreamingTest {

    private final ReconciliationService service =
        new ReconciliationService(null, null, null, null, null, null, 2, null, null, null, null, null, null, null);

    @Test
    void streamParseOfTenThousandRowsReturnsAllRows() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("statement_ref,payment_ref,amount_paise,currency,value_date\n".getBytes(StandardCharsets.UTF_8));
        for (int i = 1; i <= 10_000; i++) {
            out.write(("STMT-" + i + ",PAY-" + i + "," + (1000 + i) + ",INR,2026-12-02\n")
                .getBytes(StandardCharsets.UTF_8));
        }
        var rows = service.parseAndValidate(new ByteArrayInputStream(out.toByteArray()));
        assertEquals(10_000, rows.size());
        assertEquals("PAY-1", rows.get(0).paymentRef());
        assertEquals("PAY-10000", rows.get(9_999).paymentRef());
        assertEquals(11_000, rows.get(9_999).amountPaise());
    }

    @Test
    void streamParseRejectsDuplicateRefWithLineNumber() {
        String csv = "statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "STMT-1,PAY-001,10000,INR,2026-12-03\n"
            + "STMT-1,PAY-002,20000,INR,2026-12-03\n";
        ApiException ex = assertThrows(ApiException.class,
            () -> service.parseAndValidate(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8))));
        assertTrue(ex.getMessage().contains("duplicate statement_ref"));
        assertTrue(ex.getMessage().contains("line 3"));
    }

    @Test
    void parseErrorsAreCappedAtOneHundred() {
        StringBuilder csv = new StringBuilder(
            "statement_ref,payment_ref,amount_paise,currency,value_date\n");
        for (int i = 1; i <= 150; i++) {
            csv.append("STMT-").append(i).append(",PAY-").append(i)
                .append(",not-a-number,INR,2026-12-03\n");
        }
        ApiException ex = assertThrows(ApiException.class,
            () -> service.parseAndValidate(csv.toString().getBytes(StandardCharsets.UTF_8)));
        String msg = ex.getMessage();
        assertTrue(msg.contains("showing first 100"), "overflow must be reported, not silently dropped");
        assertTrue(msg.contains("50 more errors"), "150 bad rows - 100 shown = 50 overflow");
        assertTrue(msg.length() < 20_000, "rejection message must stay bounded, was " + msg.length());
    }
}
