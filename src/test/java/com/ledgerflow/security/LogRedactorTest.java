package com.ledgerflow.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Log redaction (Phase 5): no credential, session token, or raw secret
 * may appear in log output. Each test feeds a realistic log line and
 * proves the sensitive value is gone while the line stays readable.
 */
class LogRedactorTest {

    @Test
    void passwordInKeyValueFormIsMasked() {
        String out = LogRedactor.redact("login failed for operator password=hunter2");
        assertFalse(out.contains("hunter2"));
        assertTrue(out.contains("password=[REDACTED]"));
    }

    @Test
    void passwordInJsonFormIsMasked() {
        String out = LogRedactor.redact("{\"password\": \"hunter2\", \"user\": \"operator\"}");
        assertFalse(out.contains("hunter2"));
        assertTrue(out.contains("\"password\": \"[REDACTED]\""));
        assertTrue(out.contains("\"user\": \"operator\""));
    }

    @Test
    void authorizationHeaderValueIsMasked() {
        String out = LogRedactor.redact("Authorization: Basic b3BlcmF0b3I6b3BlcmF0b3I=");
        assertFalse(out.contains("b3BlcmF0b3I6b3BlcmF0b3I="));
        String bearer = LogRedactor.redact("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9");
        assertFalse(bearer.contains("eyJhbGciOiJIUzI1NiJ9"));
    }

    @Test
    void tokenSecretAndSessionValuesAreMasked() {
        String out = LogRedactor.redact("reset token=abc123 secret=shh session=LF_SESSION=xyz");
        assertFalse(out.contains("abc123"));
        assertFalse(out.contains("shh"));
        assertFalse(out.contains("xyz"));
    }

    @Test
    void bcryptHashAndStripeSecretAreMasked() {
        String hash = "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";
        // Short fake secret: the redactor matches any sk_live_ suffix,
        // and a short value keeps gitleaks from flagging the test itself
        // (its stripe rule needs a 24-char suffix).
        String out = LogRedactor.redact("stored hash " + hash + " and key sk_live_abc123");
        assertFalse(out.contains(hash));
        assertFalse(out.contains("sk_live_abc123"));
        assertFalse(out.contains("abc123"));
    }

    @Test
    void newlinesAreFlattenedSoNoLogLineCanBeForged() {
        String out = LogRedactor.redact("file evil.csv\nFAKE-LOG-LINE injected\nmore");
        assertFalse(out.contains("\n"));
        assertFalse(out.contains("\r"));
        assertTrue(out.contains("FAKE-LOG-LINE injected"));
    }

    @Test
    void ordinaryTextPassesThrough() {
        assertEquals("IMPORT_METRICS import=abc file=stmt.csv rows=10",
            LogRedactor.redact("IMPORT_METRICS import=abc file=stmt.csv rows=10"));
        assertNull(LogRedactor.redact(null));
    }

    private static void assertEquals(String expected, String actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
    }
}
