package com.ledgerflow.security;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TOTP (RFC 6238) vectors and window behaviour.
 *
 * The expected values are the RFC 6238 Appendix B SHA1 vectors for the
 * ASCII secret "12345678901234567890", truncated to 6 digits (the RFC
 * prints 8 digits: 94287082, 07081804, 14050471, 89005924, 69279037,
 * 65353130). The 8-digit values were cross-checked against an
 * independent Python HMAC computation before the 6-digit truncations
 * were written into this test, so the test pins the implementation to
 * the RFC, not to itself.
 */
class TotpServiceTest {

    /** Base32 of the ASCII secret "12345678901234567890" (RFC 6238 test secret). */
    private static final String RFC_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    private TotpService serviceAt(long epochSecond) {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(epochSecond), ZoneOffset.UTC);
        return new TotpService(clock);
    }

    @Test
    void rfc6238Vectors() {
        TotpService totp = serviceAt(0);
        assertEquals("287082", totp.generateCode(RFC_SECRET, Instant.ofEpochSecond(59)));
        assertEquals("081804", totp.generateCode(RFC_SECRET, Instant.ofEpochSecond(1111111109)));
        assertEquals("050471", totp.generateCode(RFC_SECRET, Instant.ofEpochSecond(1111111111)));
        assertEquals("005924", totp.generateCode(RFC_SECRET, Instant.ofEpochSecond(1234567890)));
        assertEquals("279037", totp.generateCode(RFC_SECRET, Instant.ofEpochSecond(2000000000)));
        assertEquals("353130", totp.generateCode(RFC_SECRET, Instant.ofEpochSecond(20000000000L)));
    }

    @Test
    void base32RoundTrip() {
        TotpService totp = serviceAt(0);
        String secret = totp.generateSecret();
        assertEquals(32, secret.length(), "a 160-bit secret is 32 Base32 chars");
        assertEquals(secret, TotpService.base32Encode(TotpService.decodeBase32(secret)));
        // The RFC secret decodes back to the ASCII bytes it was made from.
        assertEquals("12345678901234567890",
            new String(TotpService.decodeBase32(RFC_SECRET),
                java.nio.charset.StandardCharsets.US_ASCII));
    }

    @Test
    void generatedSecretsAreUnique() {
        TotpService totp = serviceAt(0);
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 100; i++) {
            assertTrue(seen.add(totp.generateSecret()), "two enrolments must not share a secret");
        }
    }

    @Test
    void otpauthUriShape() {
        TotpService totp = serviceAt(0);
        String uri = totp.otpauthUri("operator", RFC_SECRET);
        assertEquals("otpauth://totp/LedgerFlow:operator?secret=" + RFC_SECRET
            + "&issuer=LedgerFlow&digits=6&period=30&algorithm=SHA1", uri);
    }

    @Test
    void verifyAcceptsCurrentAndAdjacentStepsOnly() {
        Instant now = Instant.ofEpochSecond(1234567890);
        TotpService totp = new TotpService(Clock.fixed(now, ZoneOffset.UTC));
        String current = totp.generateCode(RFC_SECRET, now);
        String previous = totp.generateCode(RFC_SECRET, now.minusSeconds(30));
        String next = totp.generateCode(RFC_SECRET, now.plusSeconds(30));
        String twoAgo = totp.generateCode(RFC_SECRET, now.minusSeconds(60));
        String twoAhead = totp.generateCode(RFC_SECRET, now.plusSeconds(60));
        assertTrue(totp.verifyCode(RFC_SECRET, current, now));
        assertTrue(totp.verifyCode(RFC_SECRET, previous, now), "one step of clock skew is tolerated");
        assertTrue(totp.verifyCode(RFC_SECRET, next, now), "one step of clock skew is tolerated");
        assertFalse(totp.verifyCode(RFC_SECRET, twoAgo, now), "two steps out is rejected");
        assertFalse(totp.verifyCode(RFC_SECRET, twoAhead, now), "two steps out is rejected");
        assertFalse(totp.verifyCode(RFC_SECRET, "000000", now));
        assertFalse(totp.verifyCode(RFC_SECRET, "12345", now), "short codes are rejected");
        assertFalse(totp.verifyCode(RFC_SECRET, null, now));
    }
}
