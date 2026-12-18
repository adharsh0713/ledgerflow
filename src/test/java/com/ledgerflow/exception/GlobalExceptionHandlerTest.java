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
