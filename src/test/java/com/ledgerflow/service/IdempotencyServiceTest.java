package com.ledgerflow.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class IdempotencyServiceTest {

    private final IdempotencyService service =
        new IdempotencyService(null, new ObjectMapper(), Clock.systemUTC());

    @Test
    void sameBodyHashesTheSame() {
        assertEquals(IdempotencyService.sha256Hex("PAY-001|10000"),
                     IdempotencyService.sha256Hex("PAY-001|10000"));
    }

    @Test
    void differentBodyHashesDifferently() {
        assertNotEquals(IdempotencyService.sha256Hex("PAY-001|10000"),
                        IdempotencyService.sha256Hex("PAY-001|10001"));
    }

    @Test
    void hashIs64HexChars() {
        String hash = IdempotencyService.sha256Hex("anything");
        assertEquals(64, hash.length());
        assertEquals(hash, hash.toLowerCase());
    }

    /**
     * Canonical (v2) hash: the same logical request hashes the same
     * whatever order the fields were supplied in.
     */
    @Test
    void canonicalHashIsIndependentOfFieldOrder() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("merchantId", "m-1");
        a.put("merchantReference", "PAY-001");
        a.put("amountPaise", 10_000L);
        a.put("currency", "INR");
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("currency", "INR");
        b.put("amountPaise", 10_000L);
        b.put("merchantReference", "PAY-001");
        b.put("merchantId", "m-1");
        assertEquals(service.canonicalHash(a), service.canonicalHash(b));
    }

    /** Currency is a business-significant field: it must change the hash. */
    @Test
    void canonicalHashIncludesCurrency() {
        Map<String, Object> inr = IdempotencyService.fields(
            "merchantId", "m-1", "merchantReference", "PAY-001",
            "amountPaise", 10_000L, "currency", "INR");
        Map<String, Object> usd = IdempotencyService.fields(
            "merchantId", "m-1", "merchantReference", "PAY-001",
            "amountPaise", 10_000L, "currency", "USD");
        assertNotEquals(service.canonicalHash(inr), service.canonicalHash(usd));
    }

    @Test
    void canonicalHashChangesWhenAmountChanges() {
        Map<String, Object> a = IdempotencyService.fields(
            "paymentId", "p-1", "amountPaise", 10_000L, "simulateFailure", false);
        Map<String, Object> b = IdempotencyService.fields(
            "paymentId", "p-1", "amountPaise", 10_001L, "simulateFailure", false);
        assertNotEquals(service.canonicalHash(a), service.canonicalHash(b));
    }

    /** An absent amount (JSON null) hashes differently from any amount. */
    @Test
    void canonicalHashDistinguishesNullAmountFromAnAmount() {
        Map<String, Object> absent = IdempotencyService.fields(
            "paymentId", "p-1", "amountPaise", null, "simulateFailure", false);
        Map<String, Object> full = IdempotencyService.fields(
            "paymentId", "p-1", "amountPaise", 10_000L, "simulateFailure", false);
        assertNotEquals(service.canonicalHash(absent), service.canonicalHash(full));
    }

    /** The legacy (v1) concat hash still reproduces the old values, so
     *  rows stored before Phase 2 keep validating under hash_version 1. */
    @Test
    void legacyHashReproducesTheOldConcat() {
        assertEquals(IdempotencyService.sha256Hex("m-1|PAY-001|10000"),
            IdempotencyService.legacyHash("m-1", "PAY-001", "10000"));
        assertEquals(IdempotencyService.sha256Hex("CAPTURE|p-1|-1"),
            IdempotencyService.legacyHash("CAPTURE", "p-1", "-1"));
    }

    @Test
    void canonicalAndLegacyHashesDifferForTheSameRequest() {
        String canonical = service.canonicalHash(IdempotencyService.fields(
            "merchantId", "m-1", "merchantReference", "PAY-001",
            "amountPaise", 10_000L, "currency", "INR"));
        String legacy = IdempotencyService.legacyHash("m-1", "PAY-001", "10000");
        assertNotEquals(canonical, legacy);
    }
}
