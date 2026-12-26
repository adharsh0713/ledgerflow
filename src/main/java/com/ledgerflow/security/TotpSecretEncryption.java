package com.ledgerflow.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * AES-256-GCM encryption for TOTP secrets at rest.
 * JDK only — no new dependency.
 *
 * <p>Key management, recorded honestly: the key comes from the
 * {@code LEDGERFLOW_TOTP_ENCRYPTION_KEY} environment variable (Base64,
 * 32 bytes) when set. When it is unset, an ephemeral key is generated
 * at startup and a loud warning is logged: MFA enrolments made under
 * the ephemeral key will NOT survive a restart or redeploy, because
 * nothing can decrypt them afterwards, so a deployment that enrols
 * users must configure the key first — see docs/OPERATIONS.md and
 * docs/SECURITY.md. A malformed key fails fast at startup (fail closed)
 * instead of silently falling back to the ephemeral key. No key is ever
 * hard-coded, logged, or stored in the database.
 *
 * <p>Format: Base64(12-byte random IV || ciphertext || 16-byte GCM tag).
 * A fresh IV per encryption; decryption failure (wrong key or tampered
 * ciphertext) throws and the caller fails closed.
 */
@Component
public class TotpSecretEncryption {

    private static final Logger log = LoggerFactory.getLogger(TotpSecretEncryption.class);
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec key;
    private final boolean ephemeral;

    public TotpSecretEncryption(
            @Value("${LEDGERFLOW_TOTP_ENCRYPTION_KEY:}") String base64Key) {
        if (base64Key == null || base64Key.isBlank()) {
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            this.key = new SecretKeySpec(bytes, "AES");
            this.ephemeral = true;
            log.warn("LEDGERFLOW_TOTP_ENCRYPTION_KEY is not set: generated an ephemeral "
                + "TOTP encryption key. MFA enrolments will NOT survive a restart or "
                + "redeploy. Set LEDGERFLOW_TOTP_ENCRYPTION_KEY (Base64, 32 bytes) to "
                + "persist enrolments across restarts.");
        } else {
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(base64Key.trim());
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException(
                    "LEDGERFLOW_TOTP_ENCRYPTION_KEY is not valid Base64", ex);
            }
            if (bytes.length != 32) {
                throw new IllegalStateException(
                    "LEDGERFLOW_TOTP_ENCRYPTION_KEY must decode to 32 bytes (AES-256)");
            }
            this.key = new SecretKeySpec(bytes, "AES");
            this.ephemeral = false;
        }
    }

    /** True when the key was generated at startup and will not survive a restart. */
    public boolean isEphemeral() {
        return ephemeral;
    }

    public String encrypt(String plaintext) {
        try {
            byte[] iv = new byte[IV_BYTES];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(
                plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] combined = new byte[IV_BYTES + ciphertext.length];
            System.arraycopy(iv, 0, combined, 0, IV_BYTES);
            System.arraycopy(ciphertext, 0, combined, IV_BYTES, ciphertext.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (Exception ex) {
            throw new IllegalStateException("TOTP secret encryption failed", ex);
        }
    }

    public String decrypt(String stored) {
        try {
            byte[] combined = Base64.getDecoder().decode(stored);
            if (combined.length <= IV_BYTES) {
                throw new IllegalStateException("Stored TOTP secret is too short");
            }
            byte[] iv = new byte[IV_BYTES];
            System.arraycopy(combined, 0, iv, 0, IV_BYTES);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] plaintext = cipher.doFinal(combined, IV_BYTES,
                combined.length - IV_BYTES);
            return new String(plaintext, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            // Wrong key (e.g. ephemeral key after a restart) or tampered
            // ciphertext: fail closed, never return a partial secret.
            throw new IllegalStateException(
                "Stored TOTP secret cannot be decrypted (wrong key or tampered data)", ex);
        }
    }
}
