package com.ledgerflow.exception;

/**
 * A JSON request body exceeded the configured size cap
 * ({@code ledgerflow.http.max-json-body-size}, default 1 MB).
 * Maps to 413 with code {@code REQUEST_BODY_TOO_LARGE} via
 * {@link GlobalExceptionHandler} — and is written directly by
 * {@link com.ledgerflow.security.JsonRequestBodySizeFilter} with the
 * same shape, because a filter runs before the DispatcherServlet and
 * {@code @RestControllerAdvice} cannot catch what it throws.
 */
public class RequestBodyTooLargeException extends RuntimeException {

    public static final String CODE = "REQUEST_BODY_TOO_LARGE";

    private final long limitBytes;

    public RequestBodyTooLargeException(long limitBytes) {
        super("Request body too large: JSON request bodies are limited to " + formatLimit(limitBytes));
        this.limitBytes = limitBytes;
    }

    public long getLimitBytes() {
        return limitBytes;
    }

    static String formatLimit(long bytes) {
        if (bytes % (1024 * 1024) == 0) {
            return (bytes / (1024 * 1024)) + " MB";
        }
        if (bytes % 1024 == 0) {
            return (bytes / 1024) + " KB";
        }
        return bytes + " bytes";
    }
}
