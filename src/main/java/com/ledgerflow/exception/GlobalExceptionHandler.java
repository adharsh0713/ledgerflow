package com.ledgerflow.exception;

import jakarta.persistence.OptimisticLockException;
import com.ledgerflow.security.LogRedactor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import com.ledgerflow.service.AuditService;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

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

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final AuditService auditService;

    public GlobalExceptionHandler(AuditService auditService) {
        this.auditService = auditService;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handleApi(ApiException ex, WebRequest req) {
        return body(ex.getStatus(), ex.getMessage(), ex.getCode(), req);
    }

    /**
     * An unreadable request body is a 400, not a 500: malformed JSON,
     * and — since strict integer coercion (JacksonConfig, audit
     * LF-005) — a float or string where an integer-paise amount
     * belongs. The framework message (which names the field and the
     * offending value) is not returned.
     */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(
            org.springframework.http.converter.HttpMessageNotReadableException ex, WebRequest req) {
        return body(HttpStatus.BAD_REQUEST,
            "Malformed request body: amounts must be integer paise", req);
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
     * Detection, code and message live in
     * {@link PoolExhaustionDetector}, shared with the filter path
     * , so the two paths cannot drift apart.
     * Documented in docs/OPERATIONS.md.
     */
    @ExceptionHandler({org.springframework.transaction.CannotCreateTransactionException.class,
                       java.sql.SQLTransientConnectionException.class})
    public ResponseEntity<Map<String, Object>> handlePoolExhaustion(RuntimeException ex, WebRequest req) {
        if (PoolExhaustionDetector.isPoolExhaustion(ex)) {
            return body(HttpStatus.SERVICE_UNAVAILABLE,
                PoolExhaustionDetector.MESSAGE,
                PoolExhaustionDetector.CODE, req);
        }
        return body(HttpStatus.INTERNAL_SERVER_ERROR,
            "An unexpected error occurred. Please try again later.", req);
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

    /**
     * LF-010: malformed client input is a 400, not a 500. A bogus enum
     * filter ({@code GET /payments?status=BOGUS}), a garbage UUID in a
     * path/query value, or an unparseable number all surface as
     * MethodArgumentTypeMismatchException; a malformed JSON body as
     * HttpMessageNotReadableException; a missing required parameter as
     * MissingServletRequestParameterException. Messages name the
     * parameter only — the rejected value is never echoed back.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex, WebRequest req) {
        return body(HttpStatus.BAD_REQUEST,
            "Invalid value for parameter '" + ex.getName() + "'", req);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(
            HttpMessageNotReadableException ex, WebRequest req) {
        return body(HttpStatus.BAD_REQUEST, "Malformed request body", req);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> handleMissingParameter(
            MissingServletRequestParameterException ex, WebRequest req) {
        return body(HttpStatus.BAD_REQUEST,
            "Missing required parameter '" + ex.getParameterName() + "'", req);
    }

    /** Wrong HTTP method on a known path: 405, not the catch-all 500. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex, WebRequest req) {
        return body(HttpStatus.METHOD_NOT_ALLOWED,
            "Method not allowed: '" + ex.getMethod() + "' is not supported for this endpoint", req);
    }

    /**
     * Phase 5: an unmatched path is a 404, not a 500. Before this fix an
     * unmatched {@code /api/v1/**} path (e.g. {@code /api/v1/fixtures},
     * {@code /api/v1/does-not-exist}) fell into the catch-all and came
     * back 500 with the generic body (found during Phase 4 live
     * verification), which is indistinguishable from a retryable server
     * error. Spring raises NoResourceFoundException (Spring 6.1+) or
     * NoHandlerFoundException for an unmapped path; both map here.
     */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Map<String, Object>> handleNoResource(Exception ex, WebRequest req) {
        return body(HttpStatus.NOT_FOUND, "Not found: no such endpoint", req);
    }

    /**
     * Phase 5: an upload over the 20 MB multipart limit (application.yml)
     * is a 413, not a 500. A malformed multipart request is a 400.
     * Neither response includes the framework's message, which can
     * contain the field name, size limits and internal paths.
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleOversizeUpload(
            MaxUploadSizeExceededException ex, WebRequest req) {
        return body(HttpStatus.PAYLOAD_TOO_LARGE,
            "Upload too large: the maximum statement file size is 20 MB", "UPLOAD_TOO_LARGE", req);
    }

    /**
     * a JSON body over the 1 MB cap (default;
     * {@code ledgerflow.http.max-json-body-size}) is a 413, not a
     * 500. The filter writes this same code and message directly
     * (a filter runs before the DispatcherServlet, so this advice
     * cannot catch what it throws); this mapping is the canonical
     * definition for any non-filter throw site. Distinct code from
     * the upload cap ({@code UPLOAD_TOO_LARGE}) so a client can tell
     * which limit it hit: this one is the JSON body, that one is the
     * multipart statement file.
     */
    @ExceptionHandler(RequestBodyTooLargeException.class)
    public ResponseEntity<Map<String, Object>> handleRequestBodyTooLarge(
            RequestBodyTooLargeException ex, WebRequest req) {
        return body(HttpStatus.PAYLOAD_TOO_LARGE,
            ex.getMessage(), RequestBodyTooLargeException.CODE, req);
    }

    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<Map<String, Object>> handleMultipart(
            MultipartException ex, WebRequest req) {
        return body(HttpStatus.BAD_REQUEST, "Malformed multipart request", req);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleDenied(AccessDeniedException ex, WebRequest req) {
        auditService.logDenied("ACCESS_DENIED", "HttpRequest",
            req.getDescription(false).replace("uri=", ""),
            "Forbidden: " + req.getDescription(false).replace("uri=", ""));
        return body(HttpStatus.FORBIDDEN, "Forbidden: this role may not perform this operation", req);
    }

    /**
     * Catch-all. The message is generic on purpose: the exception's own
     * message is never returned. The failure IS logged server-side (the
     * handler previously logged nothing), but only through
     * {@link LogRedactor}: the exception message can contain SQL text,
     * a credential, or a user-supplied value, so it is redacted and
     * flattened to one line before it reaches the log. The log line
     * carries the same correlationId as the response, so an operator can
     * join a client report to the server-side detail.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleOther(Exception ex, WebRequest req) {
        String correlationId = UUID.randomUUID().toString();
        log.warn("Unhandled error correlationId={} type={} message={}",
            correlationId, ex.getClass().getSimpleName(),
            LogRedactor.redact(String.valueOf(ex.getMessage())));
        return body(HttpStatus.INTERNAL_SERVER_ERROR,
            "An unexpected error occurred. Please try again later.", null, correlationId, req);
    }

    private ResponseEntity<Map<String, Object>> body(HttpStatus status, String message, WebRequest req) {
        return body(status, message, null, req);
    }

    private ResponseEntity<Map<String, Object>> body(HttpStatus status, String message,
                                                     String code, WebRequest req) {
        return body(status, message, code, UUID.randomUUID().toString(), req);
    }

    private ResponseEntity<Map<String, Object>> body(HttpStatus status, String message,
                                                     String code, String correlationId, WebRequest req) {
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
