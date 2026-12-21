package com.ledgerflow.security;

import com.ledgerflow.exception.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 3: small general fixed-window rate limiter for the API, reusing
 * the {@link LoginRateLimiter} pattern (in-memory, per-key counters, no
 * DB). Login keeps its own stricter limiter (5 failures / 15 min +
 * DB lock); this one covers statement uploads and expensive list
 * endpoints. Limits are documented in docs/API.md. Exceeding a limit is
 * a 429 with code {@code RATE_LIMITED}, never a 500 and never a silent
 * queue: the caller backs off and retries with the same idempotency key
 * where one applies.
 *
 * <p>Fixed windows (not sliding): a key's counter resets when its window
 * elapses. In-memory only, so a restart resets counters and each app
 * instance counts separately — acceptable for v1; the limits are abuse
 * control, not billing.
 */
@Component
public class ApiRateLimiter {

    /** Statement uploads: 10 per tenant-actor per minute. */
    public static final int UPLOAD_LIMIT_PER_MINUTE = 10;
    /**
     * Payment/merchant/exception list reads: 1,200 per actor per minute
     * (20/s). Calibrated 2026-12-06 against the load test: a single
     * back-to-back client issues ~9 list reads/s, so a 120/min cap
     * (2/s) would trip on any fast paging or automated client, while
     * 20/s sustained from one actor is still abuse. The doc's
     * 25-concurrent load test paces each VU to ~1 req/s, so it runs
     * inside this cap; a single actor issuing back-to-back requests at
     * 25-VU volume is limiter-bound by design, not by the database.
     */
    public static final int LIST_LIMIT_PER_MINUTE = 1200;
    /**
     * Payment writes: 600 per actor per minute (10/s). A create +
     * authorize + capture flow is 3 writes per payment, so this allows
     * ~3 payments/s per actor — enough for the doc's 10-concurrent
     * load test with paced VUs, while a runaway client is still cut off.
     */
    public static final int WRITE_LIMIT_PER_MINUTE = 600;

    private record Window(int count, Instant windowStart) {}

    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    /** Returns true when the call is allowed; false when the limit is hit. */
    public boolean tryAcquire(String key, int limit, Duration window) {
        Instant now = Instant.now();
        Window result = windows.compute(key, (k, prev) -> {
            if (prev == null || now.isAfter(prev.windowStart().plus(window))) {
                return new Window(1, now);
            }
            return new Window(prev.count() + 1, prev.windowStart());
        });
        return result.count() <= limit;
    }

    /** Throws a 429 {@link ApiException} when the limit is hit. */
    public void check(String key, int limit, Duration window) {
        if (!tryAcquire(key, limit, window)) {
            throw ApiException.withCode(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                "Too many requests for " + key + "; retry after " + window.toSeconds() + " seconds");
        }
    }

    /** Uploads: one bucket per actor (the tenant is implied by the session). */
    public void checkUpload(String actor) {
        check("upload:" + actor, UPLOAD_LIMIT_PER_MINUTE, Duration.ofMinutes(1));
    }

    /** Expensive list endpoints: one bucket per actor + endpoint group. */
    public void checkList(String actor, String group) {
        check("list:" + group + ":" + actor, LIST_LIMIT_PER_MINUTE, Duration.ofMinutes(1));
    }

    /** Payment writes: one bucket per actor. */
    public void checkWrite(String actor) {
        check("write:" + actor, WRITE_LIMIT_PER_MINUTE, Duration.ofMinutes(1));
    }
}
