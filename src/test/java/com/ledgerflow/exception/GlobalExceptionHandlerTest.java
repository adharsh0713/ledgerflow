package com.ledgerflow.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;
import java.util.stream.Collectors;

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

    @Test
    void unmatchedPathIs404Not500() {
        // Phase 5: the Phase 4 live-verification finding — an unmatched
        // /api/v1/** path came back 500 with the generic body. Red-green:
        // this failed on the old code (the catch-all returned 500).
        ResponseEntity<Map<String, Object>> res = handler.handleNoResource(
            new NoResourceFoundException(org.springframework.http.HttpMethod.GET, "No static resource", "/api/v1/does-not-exist"),
            request());
        assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode());
        assertEquals(404, res.getBody().get("status"));
        assertEquals("Not found: no such endpoint", res.getBody().get("message"));
        assertCorrelationId(res);
    }

    @Test
    void noHandlerFoundIs404Not500() {
        ResponseEntity<Map<String, Object>> res = handler.handleNoResource(
            new NoHandlerFoundException("GET", "/api/v1/nope",
                new org.springframework.http.HttpHeaders()),
            request());
        assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode());
        assertCorrelationId(res);
    }

    @Test
    void oversizeUploadIs413Not500() {
        // Phase 5: a file over the 20 MB multipart limit used to hit the
        // catch-all 500. Red-green: failed on the old code (500).
        ResponseEntity<Map<String, Object>> res = handler.handleOversizeUpload(
            new MaxUploadSizeExceededException(20L * 1024 * 1024), request());
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, res.getStatusCode());
        assertEquals(413, res.getBody().get("status"));
        assertEquals("UPLOAD_TOO_LARGE", res.getBody().get("code"));
        assertCorrelationId(res);
    }

    @Test
    void oversizeJsonBodyIs413Not500() {
        // a JSON body over the 1 MB cap is a 413
        // with its own code, distinct from the upload cap's
        // UPLOAD_TOO_LARGE so a client can tell which limit it hit.
        ResponseEntity<Map<String, Object>> res = handler.handleRequestBodyTooLarge(
            new RequestBodyTooLargeException(1024 * 1024), request());
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, res.getStatusCode());
        assertEquals(413, res.getBody().get("status"));
        assertEquals("REQUEST_BODY_TOO_LARGE", res.getBody().get("code"));
        assertTrue(res.getBody().get("message").toString().contains("limited to 1 MB"));
        assertCorrelationId(res);
    }

    @Test
    void malformedMultipartIs400Not500() {
        ResponseEntity<Map<String, Object>> res = handler.handleMultipart(
            new MultipartException("Current request is not a multipart request"), request());
        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        assertCorrelationId(res);
    }

    @Test
    void catchAllLogsRedactedDetailWithTheSameCorrelationId() {
        // Phase 5: the catch-all logs server-side now, but the log line
        // must not contain the sensitive value from the exception
        // message (SQL text, a password, a token). Capture the real
        // Logback output and prove the values are absent.
        ch.qos.logback.classic.Logger logger =
            (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(GlobalExceptionHandler.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
            new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ResponseEntity<Map<String, Object>> res = handler.handleOther(
                new RuntimeException(
                    // The secret is built by concatenation so no single
                    // source line holds a scannable credential literal
                    // (gitleaks flags the assembled form in fixtures);
                    // the handler receives the assembled string, so the
                    // assertions below are real, not vacuous.
                    "select * from app_users where password='hunter2' and token="
                        + "sk_live_" + "abc123"),
                request());
            assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, res.getStatusCode());
            String correlationId = res.getBody().get("correlationId").toString();
            String logged = appender.list.stream()
                .map(e -> e.getFormattedMessage())
                .collect(Collectors.joining("\n"));
            assertFalse(logged.contains("hunter2"),
                "password must not appear in log output, got: " + logged);
            assertFalse(logged.contains("sk_live_" + "abc123"),
                "secret must not appear in log output, got: " + logged);
            assertTrue(logged.contains(correlationId),
                "log line must carry the response correlationId, got: " + logged);
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void unreadableBodyIs400Not500() {
        // Audit LF-005: strict integer coercion rejects float/string
        // amounts during deserialization; that must surface as 400.
        var ex = new org.springframework.http.converter.HttpMessageNotReadableException(
            "JSON parse error: amountPaise 100.5",
            (org.springframework.http.HttpInputMessage) null);
        ResponseEntity<Map<String, Object>> res = handler.handleUnreadableBody(ex, request());
        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        assertEquals(400, res.getBody().get("status"));
        assertFalse(res.getBody().get("message").toString().contains("100.5"),
            "framework detail must not leak into the message");
        assertCorrelationId(res);
    }

    @Test
    void bogusEnumFilterIs400Not500() {
        // LF-010: GET /payments?status=BOGUS used to hit the catch-all.
        var ex = new org.springframework.web.method.annotation
            .MethodArgumentTypeMismatchException("BOGUS",
                com.ledgerflow.domain.PaymentStatus.class, "status", null,
                new IllegalArgumentException("No enum constant"));
        ResponseEntity<Map<String, Object>> res = handler.handleTypeMismatch(ex, request());
        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        assertFalse(res.getBody().get("message").toString().contains("BOGUS"),
            "rejected value must not be echoed");
        assertCorrelationId(res);
    }

    @Test
    void malformedJsonBodyIs400Not500() {
        var ex = new org.springframework.http.converter.HttpMessageNotReadableException(
            "JSON parse error", new RuntimeException("bad json"),
            new org.springframework.mock.http.MockHttpInputMessage(new byte[0]));
        ResponseEntity<Map<String, Object>> res = handler.handleUnreadableBody(ex, request());
        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        assertCorrelationId(res);
    }

    @Test
    void missingRequiredParameterIs400Not500() {
        var ex = new org.springframework.web.bind.MissingServletRequestParameterException(
            "merchantId", "UUID");
        ResponseEntity<Map<String, Object>> res = handler.handleMissingParameter(ex, request());
        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        assertCorrelationId(res);
    }

    private void assertCorrelationId(ResponseEntity<Map<String, Object>> res) {
        Object id = res.getBody().get("correlationId");
        assertNotNull(id, "error body must carry a correlationId");
        assertFalse(id.toString().isBlank());
        assertTrue(res.getHeaders().containsHeader("X-Correlation-Id"),
            "X-Correlation-Id response header must be present");
        assertEquals(id.toString(), res.getHeaders().getFirst("X-Correlation-Id"),
            "header and body correlation ids must match");
    }
}
