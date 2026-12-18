package com.ledgerflow.security;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Login rate limiting / lockout (SAAS §8.1, §16.1). Pure logic, no DB:
 * 5 failed attempts for one (email, IP) key within 15 minutes locks that
 * key out for 15 minutes. A successful login clears the key. The account
 * itself is also locked in the DB (AppUser.lockedUntil) by AuthService.
 */
@Component
public class LoginRateLimiter {

    public static final int MAX_ATTEMPTS = 5;
    public static final Duration WINDOW = Duration.ofMinutes(15);

    private record Attempt(int failures, Instant firstFailure, Instant lockedUntil) {}

    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();

    public boolean isLockedOut(String key) {
        Attempt a = attempts.get(key);
        if (a == null) return false;
        if (a.lockedUntil() != null && Instant.now().isBefore(a.lockedUntil())) return true;
        if (a.lockedUntil() != null) attempts.remove(key);
        return false;
    }

    public void recordFailure(String key) {
        attempts.compute(key, (k, prev) -> {
            Instant now = Instant.now();
            if (prev == null || now.isAfter(prev.firstFailure().plus(WINDOW))) {
                return new Attempt(1, now, null);
            }
            int failures = prev.failures() + 1;
            Instant locked = failures >= MAX_ATTEMPTS ? now.plus(WINDOW) : prev.lockedUntil();
            return new Attempt(failures, prev.firstFailure(), locked);
        });
    }

    public void recordSuccess(String key) {
        attempts.remove(key);
    }

    public int failureCount(String key) {
        Attempt a = attempts.get(key);
        return a == null ? 0 : a.failures();
    }
}
