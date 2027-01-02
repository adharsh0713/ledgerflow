package com.ledgerflow.exception;

import org.springframework.http.HttpStatus;

/** Business error carrying the HTTP status the client should see. */
public class ApiException extends RuntimeException {
    private final HttpStatus status;
    /** Stable machine-readable error code, e.g. IDEMPOTENCY_IN_PROGRESS.
     *  Null for errors that predate codes; the handler omits it then. */
    private final String code;
    /** Structured extra body fields (LF-016: approvalId on 202). */
    private final java.util.Map<String, Object> fields;

    public ApiException(HttpStatus status, String message) {
        this(status, null, message);
    }

    public ApiException(HttpStatus status, String code, String message) {
        this(status, code, message, java.util.Map.of());
    }

    public ApiException(HttpStatus status, String code, String message,
            java.util.Map<String, Object> fields) {
        super(message);
        this.status = status;
        this.code = code;
        this.fields = fields;
    }

    public java.util.Map<String, Object> getFields() {
        return fields;
    }

    /** 202 with structured fields, not prose-only (LF-016). */
    public static ApiException accepted(String message, java.util.Map<String, Object> fields) {
        return new ApiException(HttpStatus.ACCEPTED, "APPROVAL_REQUIRED", message, fields);
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    /** Error with a stable machine-readable code (see docs/RETRY_POLICY.md). */
    public static ApiException withCode(HttpStatus status, String code, String message) {
        return new ApiException(status, code, message);
    }

    public static ApiException notFound(String what) {
        return new ApiException(HttpStatus.NOT_FOUND, what + " not found");
    }

    public static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }

    public static ApiException badRequest(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, message);
    }

    public static ApiException unprocessable(String message) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, message);
    }

    public static ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, message);
    }

    public static ApiException unauthorized(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, message);
    }

    /** Phase 5: wrong file type on upload (extension/MIME gate). */
    public static ApiException unsupportedMediaType(String message) {
        return new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", message);
    }
}
