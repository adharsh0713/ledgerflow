package com.ledgerflow.exception;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * the pool-exhaustion detection shared by the
 * handler path and the filter path. The detector is the single
 * definition of "pool exhaustion" — the handler and the three
 * DB-touching filters all call it, so a cause chain that is a 503
 * in one place cannot be a 401/500 in another.
 */
class PoolExhaustionDetectorTest {

    private static CannotCreateTransactionException poolChain(String message) {
        var cause = new java.sql.SQLTransientConnectionException(message);
        return new CannotCreateTransactionException(
            "Could not open JDBC Connection for transaction", cause);
    }

    @Test
    void transientConnectionExceptionIsPoolExhaustion() {
        assertTrue(PoolExhaustionDetector.isPoolExhaustion(
            new java.sql.SQLTransientConnectionException(
                "HikariPool - Connection is not available, request timed out after 5000ms")));
    }

    @Test
    void wrappedHikariTimeoutIsPoolExhaustion() {
        assertTrue(PoolExhaustionDetector.isPoolExhaustion(
            poolChain("HikariPool - Connection is not available, request timed out after 5000ms")));
    }

    @Test
    void unableToAcquireJdbcConnectionMessageIsPoolExhaustion() {
        assertTrue(PoolExhaustionDetector.isPoolExhaustion(
            new RuntimeException("Unable to acquire JDBC Connection")));
    }

    @Test
    void nonTransientConnectionExceptionIsPoolExhaustion() {
        assertTrue(PoolExhaustionDetector.isPoolExhaustion(
            new java.sql.SQLNonTransientConnectionException("Connection refused")));
    }

    @Test
    void hikariPoolInitialisationFailureIsPoolExhaustion() {
        assertTrue(PoolExhaustionDetector.isPoolExhaustion(
            new com.zaxxer.hikari.pool.HikariPool.PoolInitializationException(
                new RuntimeException("pool failed to start"))));
    }

    @Test
    void nonPoolTransactionFailureIsNotPoolExhaustion() {
        // Only the pool-exhaustion cause chain maps to 503; any other
        // failure must not be disguised as degradation.
        assertFalse(PoolExhaustionDetector.isPoolExhaustion(
            new CannotCreateTransactionException(
                "Could not open JDBC Connection for transaction",
                new RuntimeException("something else broke"))));
        assertFalse(PoolExhaustionDetector.isPoolExhaustion(
            new RuntimeException("boom")));
        assertFalse(PoolExhaustionDetector.isPoolExhaustion(null));
    }

    @Test
    void writerProducesStandardErrorShape() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();

        PoolExhaustionDetector.writeServiceUnavailable(
            res, "/api/v1/merchants", poolChain("HikariPool - Connection is not available"));

        assertEquals(503, res.getStatus());
        assertEquals("application/json", res.getContentType());
        String body = res.getContentAsString();
        assertTrue(body.contains("\"status\":503"), body);
        assertTrue(body.contains("\"error\":\"Service Unavailable\""), body);
        assertTrue(body.contains("\"code\":\"POOL_EXHAUSTED\""), body);
        assertTrue(body.contains("\"message\":\"Service temporarily unavailable: "
            + "the database connection pool is exhausted; retry shortly\""), body);
        assertTrue(body.contains("\"path\":\"/api/v1/merchants\""), body);
        String header = res.getHeader("X-Correlation-Id");
        assertNotNull(header, "X-Correlation-Id header must be present");
        assertTrue(!header.isBlank());
        assertTrue(body.contains("\"correlationId\":\"" + header + "\""),
            "body and header correlation ids must match, got: " + body);
    }
}
