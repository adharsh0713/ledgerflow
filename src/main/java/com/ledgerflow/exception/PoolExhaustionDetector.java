package com.ledgerflow.exception;

import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;

/**
 * Pool-exhaustion detection, shared by the handler path and the
 * filter path .
 *
 * <p>Phase 3 mapped pool-exhaustion cause chains to 503
 * {@code POOL_EXHAUSTED} in {@link GlobalExceptionHandler}, but a
 * filter runs before the DispatcherServlet, so
 * {@code @RestControllerAdvice} cannot catch what a filter throws:
 * a pool failure inside {@code SessionAuthenticationFilter} (or the
 * API-credential / CSRF filters, which also do DB work on the
 * request path) fell through to a 401 or propagated as a 500
 * instead. The detection logic lived in the handler only, so the
 * filter could not reuse it; it lives here now, and both paths use
 * the same cause-chain walk, the same code and the same message, so
 * they cannot drift apart.
 *
 * <p>Only the pool-exhaustion cause chain maps to 503 — any other
 * failure is still a 500 (handler) or propagates / falls through
 * (filters), so a real bug is not disguised as degradation. The
 * 503 body written by {@link #writeServiceUnavailable} is the
 * standard error shape ({@code timestamp / status / error / message
 * / code / path / correlationId} plus the {@code X-Correlation-Id}
 * header), identical to the handler's body.
 */
public final class PoolExhaustionDetector {

    private static final Logger log = LoggerFactory.getLogger(PoolExhaustionDetector.class);

    /** Error code for a pool-exhaustion 503, on both paths. */
    public static final String CODE = "POOL_EXHAUSTED";

    /** Message for a pool-exhaustion 503, on both paths. */
    public static final String MESSAGE =
        "Service temporarily unavailable: the database connection pool is exhausted; retry shortly";

    private PoolExhaustionDetector() {
    }

    /**
     * Walks the cause chain for a pool-exhaustion signature: a
     * transient / non-transient connection exception, a Hikari pool
     * initialisation failure, or one of the Hikari / JDBC messages
     * that mean "no connection was available in time". Moved verbatim
     * from {@code GlobalExceptionHandler.handlePoolExhaustion}
     * (Phase 3) so the two paths stay consistent.
     */
    public static boolean isPoolExhaustion(Throwable ex) {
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
     * Writes the 503 {@code POOL_EXHAUSTED} response in the standard
     * error shape, for a filter that has caught a pool-exhaustion
     * failure. The caller must return without continuing the chain
     * after this. The log line carries the path, the exception's
     * class name and the correlationId — never the exception message,
     * which can contain SQL text or connection detail.
     */
    public static void writeServiceUnavailable(HttpServletResponse response, String path,
                                               Throwable cause) throws IOException {
        String correlationId = UUID.randomUUID().toString();
        log.warn("Database connection pool exhausted path={} type={} correlationId={}",
            path, cause == null ? "-" : cause.getClass().getSimpleName(), correlationId);
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setContentType("application/json");
        response.setHeader("X-Correlation-Id", correlationId);
        response.getWriter().write("{"
            + "\"timestamp\":\"" + Instant.now() + "\","
            + "\"status\":503,"
            + "\"error\":\"Service Unavailable\","
            + "\"message\":\"" + MESSAGE + "\","
            + "\"code\":\"" + CODE + "\","
            + "\"path\":\"" + escapeJson(path) + "\","
            + "\"correlationId\":\"" + correlationId + "\""
            + "}");
    }

    private static String escapeJson(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
