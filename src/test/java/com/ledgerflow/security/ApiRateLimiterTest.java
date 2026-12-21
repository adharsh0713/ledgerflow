package com.ledgerflow.security;

import com.ledgerflow.exception.ApiException;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Phase 3: fixed-window limiting — N allowed, N+1 rejected with 429. */
class ApiRateLimiterTest {

    @Test
    void limitAllowsUpToLimitThenRejects() {
        ApiRateLimiter limiter = new ApiRateLimiter();
        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryAcquire("k", 3, Duration.ofMinutes(1)));
        }
        assertFalse(limiter.tryAcquire("k", 3, Duration.ofMinutes(1)));
    }

    @Test
    void differentKeysHaveSeparateBuckets() {
        ApiRateLimiter limiter = new ApiRateLimiter();
        assertTrue(limiter.tryAcquire("a", 1, Duration.ofMinutes(1)));
        assertTrue(limiter.tryAcquire("b", 1, Duration.ofMinutes(1)));
        assertFalse(limiter.tryAcquire("a", 1, Duration.ofMinutes(1)));
    }

    @Test
    void windowExpiryResetsTheBucket() throws InterruptedException {
        ApiRateLimiter limiter = new ApiRateLimiter();
        assertTrue(limiter.tryAcquire("k", 1, Duration.ofMillis(50)));
        assertFalse(limiter.tryAcquire("k", 1, Duration.ofMillis(50)));
        Thread.sleep(80);
        assertTrue(limiter.tryAcquire("k", 1, Duration.ofMillis(50)));
    }

    @Test
    void checkThrows429WithRateLimitedCode() {
        ApiRateLimiter limiter = new ApiRateLimiter();
        limiter.check("k", 1, Duration.ofMinutes(1));
        ApiException ex = assertThrows(ApiException.class,
            () -> limiter.check("k", 1, Duration.ofMinutes(1)));
        assertEquals(429, ex.getStatus().value());
        assertEquals("RATE_LIMITED", ex.getCode());
    }
}
