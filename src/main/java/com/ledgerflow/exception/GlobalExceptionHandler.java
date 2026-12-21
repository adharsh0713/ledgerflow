package com.ledgerflow.exception;

import jakarta.persistence.OptimisticLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import com.ledgerflow.service.AuditService;
import org.springframework.web.context.request.WebRequest;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * One consistent error shape for every endpoint:
 * {@code timestamp / status / error / message / path / correlationId},
 * plus an {@code X-Correlation-Id} response header carrying the same id
 * so a client can quote it when reporting a failure.
 *
 * Error messages are deliberately safe: the catch-all never returns the
 * exception's own message, so internal / SQL detail cannot leak to clients.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private final AuditService auditService;

    public GlobalExceptionHandler(AuditService auditService) {
        this.auditService = auditService;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handleApi(ApiException ex, WebRequest req) {
        return body(ex.getStatus(), ex.getMessage(), ex.getCode(), req);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(
            MethodArgumentNotValidException ex, WebRequest req) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
            .map(e -> e.getField() + ": " + e.getDefaultMessage())
            .collect(Collectors.joining("; "));
        return body(HttpStatus.BAD_REQUEST, "Validation failed: " + detail, req);
    }

    /** Unique-constraint / optimistic-lock races surface as 409, not 500. */
    @ExceptionHandler({DataIntegrityViolationException.class, OptimisticLockException.class})
    public ResponseEntity<Map<String, Object>> handleConflict(RuntimeException ex, WebRequest req) {
        return body(HttpStatus.CONFLICT,
            "Conflict: a concurrent or duplicate operation was rejected (" + ex.getClass().getSimpleName() + ")", req);
    }

    /**
     * Phase 3: pool exhaustion is a controlled 503 (degraded), not a 500
     * and not an unbounded queue. Hikari's connection timeout is 5 s
     * (application.yml); when no connection is available the failure
     * surfaces as CannotCreateTransactionException wrapping a connection
     * exception, or as a SQLTransientConnectionException. Only that cause
     * chain maps to 503 — any other CannotCreateTransactionException is
     * still a 500, so a real bug is not disguised as degradation.
     * Documented in docs/OPERATIONS.md.
     */
    @ExceptionHandler({org.springframework.transaction.CannotCreateTransactionException.class,
                       java.sql.SQLTransientConnectionException.class})
    public ResponseEntity<Map<String, Object>> handlePoolExhaustion(RuntimeException ex, WebRequest req) {
        if (isPoolExhaustion(ex)) {
            return body(HttpStatus.SERVICE_UNAVAILABLE,
                "Service temporarily unavailable: the database connection pool is exhausted; retry shortly",
                "POOL_EXHAUSTED", req);
        }
        return body(HttpStatus.INTERNAL_SERVER_ERROR,
            "An unexpected error occurred. Please try again later.", req);
    }

    private static boolean isPoolExhaustion(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLTransientConnectionException
                    || t instanceof java.sql.SQLNonTransientConnectionException
                    || t instanceof com.zaxxer.hikari.pool.HikariPool.PoolInitializationException) {
                return true;
            }
            String msg = t.getMessage();
            if (msg != null && (msg.contains("Connection is not available")
                    || msg.contains("Unable to acquire JDBC Connection")
                    || msg.contains("Connection timed out")
                    || msg.contains("Timeout after"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Invalid lifecycle transitions are a client error, not a server error.
     * {@code PaymentStatus.checkTransitionTo} and {@code PaymentService.refund}
     * throw IllegalStateException with a message starting
     * "Invalid payment transition"; those map to 409 so callers can apply
     * the retry taxonomy (a 409 is not retryable, a 500 is).
     * Any other IllegalStateException is an internal bug (e.g. an unbalanced
     * journal entry, a corrupt idempotency record) and stays a 500 with a
     * generic message.
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> handleInvalidState(IllegalStateException ex, WebRequest req) {
        if (ex.getMessage() != null && ex.getMessage().startsWith("Invalid payment transition")) {
            return body(HttpStatus.CONFLICT,
                "Conflict: this operation is not allowed in the payment's current state", req);
        }
        return body(HttpStatus.INTERNAL_SERVER_ERROR,
            "An unexpected error occurred. Please try again later.", req);
    }

    /** Wrong HTTP method on a known path: 405, not the catch-all 500. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex, WebRequest req) {
        return body(HttpStatus.METHOD_NOT_ALLOWED,
            "Method not allowed: '" + ex.getMethod() + "' is not supported for this endpoint", req);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleDenied(AccessDeniedException ex, WebRequest req) {
        auditService.logDenied("ACCESS_DENIED", "HttpRequest",
            req.getDescription(false).replace("uri=", ""),
            "Forbidden: " + req.getDescription(false).replace("uri=", ""));
        return body(HttpStatus.FORBIDDEN, "Forbidden: this role may not perform this operation", req);
    }

    /** Catch-all. The message is generic on purpose: the exception's own message is never returned. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleOther(Exception ex, WebRequest req) {
        return body(HttpStatus.INTERNAL_SERVER_ERROR,
            "An unexpected error occurred. Please try again later.", req);
    }

    private ResponseEntity<Map<String, Object>> body(HttpStatus status, String message, WebRequest req) {
        return body(status, message, null, req);
    }

    private ResponseEntity<Map<String, Object>> body(HttpStatus status, String message,
                                                     String code, WebRequest req) {
        String correlationId = UUID.randomUUID().toString();
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("timestamp", Instant.now().toString());
        b.put("status", status.value());
        b.put("error", status.getReasonPhrase());
        b.put("message", message);
        if (code != null) b.put("code", code);
        b.put("path", req.getDescription(false).replace("uri=", ""));
        b.put("correlationId", correlationId);
        return ResponseEntity.status(status)
            .header("X-Correlation-Id", correlationId)
            .body(b);
    }
}
