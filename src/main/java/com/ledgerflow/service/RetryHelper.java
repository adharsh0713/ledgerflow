package com.ledgerflow.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.TransientDataAccessException;

import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Bounded retry for transient database errors only (reliability §5).
 *
 * <p>Retried: deadlock victim and serialization failure — SQLSTATE
 * {@code 40P01} (deadlock_detected) and {@code 40001}
 * (serialization_failure) — and Spring's {@code DeadlockLoser} mapping
 * of the same. Each attempt re-runs the WHOLE transaction from the
 * caller: the helper must be applied outside any transaction (the
 * controllers apply it around the service call), and only to operations
 * that are idempotent (an Idempotency-Key is present), so a retried
 * attempt can never double-apply a business effect.
 *
 * <p>Never retried: validation errors, authorisation failures, invalid
 * lifecycle transitions, idempotency mismatches, business conflicts
 * (409), and any other {@code ApiException} — those are caller or state
 * problems, and retrying them would only repeat the same failure.
 * A retried operation that fails three times surfaces the last error;
 * the caller then sees a 500/409 from the handler, never a faked success.
 */
public final class RetryHelper {

    private static final Logger log = LoggerFactory.getLogger(RetryHelper.class);

    /** Transient SQLSTATEs: deadlock victim / serialization failure. */
    public static final Set<String> TRANSIENT_SQLSTATES = Set.of("40P01", "40001");

    /** Maximum attempts including the first try. */
    public static final int MAX_ATTEMPTS = 3;

    /** Base backoff between attempts; doubled per attempt plus jitter. */
    public static final long BASE_BACKOFF_MILLIS = 100;

    private RetryHelper() {}

    /** Run {@code work}, retrying only transient DB failures (see class doc). */
    public static <T> T executeWithTransientRetry(Supplier<T> work) {
        return executeWithTransientRetry(work, MAX_ATTEMPTS);
    }

    static <T> T executeWithTransientRetry(Supplier<T> work, int maxAttempts) {
        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return work.get();
            } catch (RuntimeException e) {
                lastFailure = e;
                String sqlState = sqlStateOf(e);
                if (!isTransient(e, sqlState) || attempt == maxAttempts) {
                    throw e;
                }
                long backoff = backoffMillis(attempt);
                log.warn("Transient DB failure (SQLSTATE {}) on attempt {}/{}; "
                    + "retrying whole transaction after {} ms: {}",
                    sqlState, attempt, maxAttempts, backoff, e.getMessage());
                sleep(backoff);
            }
        }
        throw lastFailure; // unreachable: the loop always returns or throws
    }

    /** True only for deadlock / serialization failures. Never true for ApiException. */
    public static boolean isTransient(RuntimeException e) {
        return isTransient(e, sqlStateOf(e));
    }

    private static boolean isTransient(RuntimeException e, String sqlState) {
        if (e instanceof com.ledgerflow.exception.ApiException) return false;
        if (e instanceof DeadlockLoserDataAccessException) return true;
        if (sqlState != null && TRANSIENT_SQLSTATES.contains(sqlState)) return true;
        // A transient Spring mapping that is not a deadlock loser (e.g. a
        // lock-acquisition timeout surfacing as transient) is NOT retried
        // here: only the two SQLSTATEs above are known-safe. Anything else
        // must be classified explicitly before it is added.
        return false;
    }

    /** Walk the cause chain for the first SQLException and return its SQLSTATE, if any. */
    public static String sqlStateOf(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof SQLException sql) {
                return sql.getSQLState();
            }
            if (t instanceof TransientDataAccessException) {
                // Spring wraps the SQLException one level down; keep walking.
            }
            t = t.getCause();
        }
        return null;
    }

    /** Exponential backoff with full jitter: base * 2^(attempt-1) + [0, base). */
    static long backoffMillis(int attempt) {
        long exponential = BASE_BACKOFF_MILLIS * (1L << (attempt - 1));
        return exponential + ThreadLocalRandom.current().nextLong(BASE_BACKOFF_MILLIS);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Retry backoff interrupted", e);
        }
    }
}
