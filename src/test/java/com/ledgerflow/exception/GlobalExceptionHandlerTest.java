package com.ledgerflow.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.context.request.WebRequest;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.ledgerflow.service.AuditService;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Error-shape contract: status codes, no internal detail, correlation id on every error. */
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler =
        new GlobalExceptionHandler(mock(AuditService.class));

    private WebRequest request() {
        WebRequest req = mock(WebRequest.class);
        when(req.getDescription(false)).thenReturn("uri=/api/v1/payments");
        return req;
    }

    @Test
    void invalidPaymentTransitionIs409Not500() {
        ResponseEntity<Map<String, Object>> res = handler.handleInvalidState(
            new IllegalStateException("Invalid payment transition: CREATED -> CAPTURED"), request());
        assertEquals(HttpStatus.CONFLICT, res.getStatusCode());
        assertEquals(409, res.getBody().get("status"));
        assertFalse(res.getBody().get("message").toString().contains("CREATED"),
            "transition detail must not leak into the message");
        assertCorrelationId(res);
    }

    @Test
    void nonTransitionIllegalStateIsStill500() {
        ResponseEntity<Map<String, Object>> res = handler.handleInvalidState(
            new IllegalStateException("Capture entry unbalanced"), request());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, res.getStatusCode());
        assertCorrelationId(res);
    }

    @Test
    void wrongMethodIs405Not500() {
        ResponseEntity<Map<String, Object>> res = handler.handleMethodNotSupported(
            new HttpRequestMethodNotSupportedException("GET"), request());
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, res.getStatusCode());
        assertEquals(405, res.getBody().get("status"));
        assertCorrelationId(res);
    }

    @Test
    void catchAllReturnsGenericMessageWithoutLeakingDetail() {
        ResponseEntity<Map<String, Object>> res = handler.handleOther(
            new RuntimeException("select * from payments where secret_column = 'x'"), request());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, res.getStatusCode());
        assertEquals("An unexpected error occurred. Please try again later.", res.getBody().get("message"));
        assertCorrelationId(res);
    }

    @Test
    void poolExhaustionIs503Not500() {
        // Phase 3: Hikari pool exhaustion is a controlled degraded 503.
        var cause = new java.sql.SQLTransientConnectionException(
            "HikariPool - Connection is not available, request timed out after 5000ms");
        var ex = new org.springframework.transaction.CannotCreateTransactionException(
            "Could not open JDBC Connection for transaction", cause);
        ResponseEntity<Map<String, Object>> res = handler.handlePoolExhaustion(ex, request());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, res.getStatusCode());
        assertEquals(503, res.getBody().get("status"));
        assertEquals("POOL_EXHAUSTED", res.getBody().get("code"));
        assertCorrelationId(res);
    }

    @Test
    void nonPoolTransactionFailureIsStill500() {
        // Only the pool-exhaustion cause chain maps to 503; any other
        // CannotCreateTransactionException stays a 500, so a real bug is
        // not disguised as degradation. Red-green: the first version of
        // this handler mapped every CannotCreateTransactionException to
        // 503, and this test failed on it.
        var ex = new org.springframework.transaction.CannotCreateTransactionException(
            "Could not open JDBC Connection for transaction",
            new RuntimeException("something else broke"));
        ResponseEntity<Map<String, Object>> res = handler.handlePoolExhaustion(ex, request());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, res.getStatusCode());
        assertCorrelationId(res);
    }

    private void assertCorrelationId(ResponseEntity<Map<String, Object>> res) {
        Object id = res.getBody().get("correlationId");
        assertNotNull(id, "error body must carry a correlationId");
        assertFalse(id.toString().isBlank());
        assertTrue(res.getHeaders().containsKey("X-Correlation-Id"),
            "X-Correlation-Id response header must be present");
        assertEquals(id.toString(), res.getHeaders().getFirst("X-Correlation-Id"),
            "header and body correlation ids must match");
    }
}
