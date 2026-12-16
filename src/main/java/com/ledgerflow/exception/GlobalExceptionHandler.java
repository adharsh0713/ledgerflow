package com.ledgerflow.exception;

import jakarta.persistence.OptimisticLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/** One consistent error shape for every endpoint. */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handleApi(ApiException ex, WebRequest req) {
        return body(ex.getStatus(), ex.getMessage(), req);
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

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleDenied(AccessDeniedException ex, WebRequest req) {
        return body(HttpStatus.FORBIDDEN, "Forbidden: this role may not perform this operation", req);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleOther(Exception ex, WebRequest req) {
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error: " + ex.getMessage(), req);
    }

    private ResponseEntity<Map<String, Object>> body(HttpStatus status, String message, WebRequest req) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("timestamp", Instant.now().toString());
        b.put("status", status.value());
        b.put("error", status.getReasonPhrase());
        b.put("message", message);
        b.put("path", req.getDescription(false).replace("uri=", ""));
        return ResponseEntity.status(status).body(b);
    }
}
