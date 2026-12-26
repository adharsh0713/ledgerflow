package com.ledgerflow.security;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AES-GCM TOTP secret encryption: round-trip, tamper, key rules. */
class TotpSecretEncryptionTest {

    /** Base64 of 32 bytes of 0x01 — a fixed test key, never a real key. */
    private static final String TEST_KEY =
        Base64.getEncoder().encodeToString(new byte[]{
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1});
    private static final String OTHER_KEY =
        Base64.getEncoder().encodeToString(new byte[]{
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2});

    @Test
    void roundTripAndFreshIvPerEncryption() {
        TotpSecretEncryption enc = new TotpSecretEncryption(TEST_KEY);
        assertFalse(enc.isEphemeral());
        String stored = enc.encrypt("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", enc.decrypt(stored));
        assertNotEquals(stored, enc.encrypt("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"),
            "a fresh random IV must make two encryptions of the same secret differ");
    }

    @Test
    void tamperedCiphertextFailsClosed() {
        TotpSecretEncryption enc = new TotpSecretEncryption(TEST_KEY);
        String stored = enc.encrypt("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        byte[] bytes = Base64.getDecoder().decode(stored);
        bytes[bytes.length - 1] ^= 0x01; // flip a bit in the GCM tag
        String tampered = Base64.getEncoder().encodeToString(bytes);
        assertThrows(IllegalStateException.class, () -> enc.decrypt(tampered));
    }

    @Test
    void wrongKeyFailsClosed() {
        TotpSecretEncryption enc = new TotpSecretEncryption(TEST_KEY);
        String stored = enc.encrypt("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        // A different key (e.g. after a restart on the ephemeral path)
        // must not decrypt: enrolments under the old key are unusable,
        // not silently readable.
        assertThrows(IllegalStateException.class,
            () -> new TotpSecretEncryption(OTHER_KEY).decrypt(stored));
    }

    @Test
    void unsetKeyIsEphemeral() {
        TotpSecretEncryption enc = new TotpSecretEncryption("");
        assertTrue(enc.isEphemeral(), "no key configured must mean the ephemeral path");
        assertEquals("secret", enc.decrypt(enc.encrypt("secret")));
    }

    @Test
    void malformedKeyFailsFastAtStartup() {
        assertThrows(IllegalStateException.class,
            () -> new TotpSecretEncryption("not-base64!!!"));
        assertThrows(IllegalStateException.class,
            () -> new TotpSecretEncryption(
                Base64.getEncoder().encodeToString(new byte[16])),
            "a 16-byte key is not AES-256 and must be rejected, not silently used");
    }
}
