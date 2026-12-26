package com.ledgerflow.security;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;

/**
 * TOTP (RFC 6238) with no new dependency — JDK {@code javax.crypto} only.
 *
 * <ul>
 *   <li>HMAC-SHA1, 30-second step, 6 digits, verification window of
 *       &plusmn;1 step (90 seconds of clock skew tolerated).</li>
 *   <li>Secrets are 160-bit (20 random bytes), Base32 (RFC 4648)
 *       encoded — the same shape Google Authenticator and every other
 *       RFC 6238 app expects.</li>
 *   <li>Code comparison is constant-time ({@code MessageDigest.isEqual}).
 *       The secret is never logged.</li>
 *   <li>Verified against the RFC 6238 Appendix B vectors in
 *       {@code TotpServiceTest}: secret {@code "12345678901234567890"}
 *       gives 287082 at t=59, 081804 at t=1111111109, 050471 at
 *       t=1111111111, 005924 at t=1234567890, 279037 at t=2000000000 and
 *       353130 at t=20000000000 (6-digit truncation of the RFC's
 *       8-digit values 94287082 / 07081804 / 14050471 / 89005924 /
 *       69279037 / 65353130, cross-checked against an independent
 *       Python HMAC computation).</li>
 * </ul>
 */
@Component
public class TotpService {

    public static final int DIGITS = 6;
    public static final int STEP_SECONDS = 30;
    /** Verification window: the current step plus one step either side. */
    public static final int WINDOW_STEPS = 1;

    private static final String BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final int SECRET_BYTES = 20;

    private final Clock clock;

    public TotpService(Clock clock) {
        this.clock = clock;
    }

    /** A fresh 160-bit secret, Base32-encoded, for enrolment. */
    public String generateSecret() {
        byte[] bytes = new byte[SECRET_BYTES];
        new SecureRandom().nextBytes(bytes);
        return base32Encode(bytes);
    }

    /** The {@code otpauth://} URI the user pastes into an authenticator app. */
    public String otpauthUri(String username, String secret) {
        return "otpauth://totp/LedgerFlow:" + username
            + "?secret=" + secret
            + "&issuer=LedgerFlow&digits=6&period=30&algorithm=SHA1";
    }

    /** The code for the step containing {@code time} (test helper / diagnostics). */
    public String generateCode(String base32Secret, Instant time) {
        return codeForStep(decodeBase32(base32Secret), time.getEpochSecond() / STEP_SECONDS);
    }

    /** True when {@code code} matches the current step or one step either side. */
    public boolean verifyCode(String base32Secret, String code, Instant now) {
        if (code == null || code.length() != DIGITS) return false;
        byte[] secret = decodeBase32(base32Secret);
        long step = now.getEpochSecond() / STEP_SECONDS;
        for (long s = step - WINDOW_STEPS; s <= step + WINDOW_STEPS; s++) {
            if (MessageDigest.isEqual(
                    codeForStep(secret, s).getBytes(StandardCharsets.US_ASCII),
                    code.getBytes(StandardCharsets.US_ASCII))) {
                return true;
            }
        }
        return false;
    }

    /** Current time per the injected clock (tests fix time). */
    public Instant now() {
        return Instant.now(clock);
    }

    private String codeForStep(byte[] secret, long step) {
        byte[] counter = new byte[8];
        for (int i = 7; i >= 0; i--) {
            counter[i] = (byte) (step & 0xff);
            step >>= 8;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret, "HmacSHA1"));
            byte[] hash = mac.doFinal(counter);
            int offset = hash[hash.length - 1] & 0x0f;
            int binary = ((hash[offset] & 0x7f) << 24)
                | ((hash[offset + 1] & 0xff) << 16)
                | ((hash[offset + 2] & 0xff) << 8)
                | (hash[offset + 3] & 0xff);
            int mod = 1;
            for (int i = 0; i < DIGITS; i++) mod *= 10;
            int value = binary % mod;
            String digits = Integer.toString(value);
            while (digits.length() < DIGITS) digits = "0" + digits;
            return digits;
        } catch (Exception ex) {
            // HmacSHA1 is guaranteed present in the JDK; this is unreachable
            // in practice and must never surface a crypto detail to callers.
            throw new IllegalStateException("TOTP computation failed", ex);
        }
    }

    /** RFC 4648 Base32, uppercase, no padding (what authenticator apps accept). */
    public static String base32Encode(byte[] data) {
        StringBuilder out = new StringBuilder((data.length * 8 + 4) / 5);
        int buffer = 0;
        int bitsLeft = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xff);
            bitsLeft += 8;
            while (bitsLeft >= 5) {
                bitsLeft -= 5;
                out.append(BASE32_ALPHABET.charAt((buffer >> bitsLeft) & 0x1f));
            }
        }
        if (bitsLeft > 0) {
            out.append(BASE32_ALPHABET.charAt((buffer << (5 - bitsLeft)) & 0x1f));
        }
        return out.toString();
    }

    /** Decodes Base32, accepting lowercase and optional {@code =} padding. */
    public static byte[] decodeBase32(String encoded) {
        String s = encoded.trim().toUpperCase().replace("=", "");
        byte[] out = new byte[s.length() * 5 / 8];
        int buffer = 0;
        int bitsLeft = 0;
        int pos = 0;
        for (int i = 0; i < s.length(); i++) {
            int v = BASE32_ALPHABET.indexOf(s.charAt(i));
            if (v < 0) throw new IllegalArgumentException("Invalid Base32 character");
            buffer = (buffer << 5) | v;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                bitsLeft -= 8;
                out[pos++] = (byte) ((buffer >> bitsLeft) & 0xff);
            }
        }
        return out;
    }
}
