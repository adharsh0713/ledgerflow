package com.ledgerflow.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class IdempotencyServiceTest {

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
}
