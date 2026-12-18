package com.ledgerflow.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Login rate limiting / lockout (SAAS §8.1): 5 failures lock the key out. */
class LoginRateLimiterTest {

    @Test
    void fiveFailuresLockOutAndSuccessClears() {
        LoginRateLimiter limiter = new LoginRateLimiter();
        String key = "user@example.com|127.0.0.1";
        for (int i = 0; i < 4; i++) {
            limiter.recordFailure(key);
            assertFalse(limiter.isLockedOut(key), "not locked after " + (i + 1));
        }
        limiter.recordFailure(key);
        assertTrue(limiter.isLockedOut(key), "locked after 5 failures");
        assertEquals(5, limiter.failureCount(key));
    }

    @Test
    void successResetsTheCounter() {
        LoginRateLimiter limiter = new LoginRateLimiter();
        String key = "user@example.com|127.0.0.1";
        limiter.recordFailure(key);
        limiter.recordFailure(key);
        limiter.recordSuccess(key);
        assertEquals(0, limiter.failureCount(key));
        assertFalse(limiter.isLockedOut(key));
    }

    @Test
    void differentKeysAreIndependent() {
        LoginRateLimiter limiter = new LoginRateLimiter();
        for (int i = 0; i < 5; i++) limiter.recordFailure("a@x|1.1.1.1");
        assertTrue(limiter.isLockedOut("a@x|1.1.1.1"));
        assertFalse(limiter.isLockedOut("b@x|1.1.1.1"));
    }
}
