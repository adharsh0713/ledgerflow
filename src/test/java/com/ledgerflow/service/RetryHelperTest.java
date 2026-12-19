package com.ledgerflow.service;

import com.ledgerflow.exception.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Retry taxonomy, unit level (reliability §5): only deadlock /
 * serialization failures are retried, with a bound; business conflicts
 * and every other error are never retried.
 */
class RetryHelperTest {

    @Test
    void deadlockVictimIsRetriedUntilSuccess() {
        AtomicInteger attempts = new AtomicInteger();
        String result = RetryHelper.executeWithTransientRetry(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new DeadlockLoserDataAccessException("deadlock", new SQLException("x", "40P01"));
            }
            return "ok";
        });
        assertEquals("ok", result);
        assertEquals(3, attempts.get());
    }

    @Test
    void serializationFailureBySqlStateIsRetried() {
        AtomicInteger attempts = new AtomicInteger();
        String result = RetryHelper.executeWithTransientRetry(() -> {
            if (attempts.incrementAndGet() < 2) {
                throw new DataIntegrityViolationException("serialization",
                    new SQLException("could not serialize", "40001"));
            }
            return "ok";
        });
        assertEquals("ok", result);
        assertEquals(2, attempts.get());
    }

    @Test
    void transientFailureGivesUpAfterThreeAttempts() {
        AtomicInteger attempts = new AtomicInteger();
        assertThrows(DeadlockLoserDataAccessException.class,
            () -> RetryHelper.executeWithTransientRetry(() -> {
                attempts.incrementAndGet();
                throw new DeadlockLoserDataAccessException("deadlock", new SQLException("x", "40P01"));
            }));
        assertEquals(RetryHelper.MAX_ATTEMPTS, attempts.get());
    }

    @Test
    void businessConflictIsNeverRetried() {
        AtomicInteger attempts = new AtomicInteger();
        ApiException ex = assertThrows(ApiException.class,
            () -> RetryHelper.executeWithTransientRetry(() -> {
                attempts.incrementAndGet();
                throw ApiException.withCode(HttpStatus.CONFLICT, "IDEMPOTENCY_MISMATCH", "different body");
            }));
        assertEquals(1, attempts.get(), "a 409 must run exactly once");
        assertEquals("IDEMPOTENCY_MISMATCH", ex.getCode());
    }

    @Test
    void validationErrorIsNeverRetried() {
        AtomicInteger attempts = new AtomicInteger();
        assertThrows(ApiException.class,
            () -> RetryHelper.executeWithTransientRetry(() -> {
                attempts.incrementAndGet();
                throw ApiException.badRequest("bad input");
            }));
        assertEquals(1, attempts.get());
    }

    @Test
    void plainUniqueViolationIsNeverRetried() {
        // A unique-constraint failure that is NOT a deadlock/serialization
        // (no 40P01/40001 SQLSTATE) is a business duplicate, not transient.
        AtomicInteger attempts = new AtomicInteger();
        assertThrows(DataIntegrityViolationException.class,
            () -> RetryHelper.executeWithTransientRetry(() -> {
                attempts.incrementAndGet();
                throw new DataIntegrityViolationException("duplicate key",
                    new SQLException("duplicate key", "23505"));
            }));
        assertEquals(1, attempts.get());
    }

    @Test
    void backoffGrowsWithAttemptAndStaysBounded() {
        long first = RetryHelper.backoffMillis(1);
        long second = RetryHelper.backoffMillis(2);
        assertTrue(first >= 100 && first < 200, "attempt 1: 100 + jitter [0,100)");
        assertTrue(second >= 200 && second < 300, "attempt 2: 200 + jitter [0,100)");
    }

    @Test
    void sqlStateIsFoundThroughTheCauseChain() {
        DataIntegrityViolationException e = new DataIntegrityViolationException("wrap",
            new RuntimeException("middle", new SQLException("leaf", "40001")));
        assertEquals("40001", RetryHelper.sqlStateOf(e));
        assertTrue(RetryHelper.isTransient(e));
    }
}
