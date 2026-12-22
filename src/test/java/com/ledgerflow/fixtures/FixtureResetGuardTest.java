package com.ledgerflow.fixtures;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The dev-only reset guard (Phase 4, SYNTHETIC_DATA §6): reset must refuse
 * unless the active profile is local or test, and must never run against
 * the hosted (Neon/Antideploy) database.
 */
class FixtureResetGuardTest {

    @Test
    void localProfileIsAllowed() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("local");
        assertDoesNotThrow(() -> FixtureResetService.requireDevOnly(env,
            "jdbc:postgresql://localhost:5432/ledgerflow_fixtures"));
    }

    @Test
    void testProfileIsAllowed() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("test");
        assertDoesNotThrow(() -> FixtureResetService.requireDevOnly(env,
            "jdbc:postgresql://localhost:5432/ledgerflow_fixtures"));
    }

    @Test
    void noActiveProfileIsRefused() {
        MockEnvironment env = new MockEnvironment();
        assertThrows(IllegalStateException.class, () -> FixtureResetService.requireDevOnly(env,
            "jdbc:postgresql://localhost:5432/ledgerflow_fixtures"));
    }

    @Test
    void productionProfileIsRefused() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod");
        assertThrows(IllegalStateException.class, () -> FixtureResetService.requireDevOnly(env,
            "jdbc:postgresql://localhost:5432/ledgerflow_fixtures"));
    }

    @Test
    void remoteHostIsRefusedEvenOnLocalProfile() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("local");
        assertThrows(IllegalStateException.class, () -> FixtureResetService.requireDevOnly(env,
            "jdbc:postgresql://db.example.com:5432/ledgerflow"));
        assertThrows(IllegalStateException.class, () -> FixtureResetService.requireDevOnly(env,
            "jdbc:postgresql://10.0.0.5:5432/ledgerflow"));
        assertThrows(IllegalStateException.class, () -> FixtureResetService.requireDevOnly(env,
            null));
    }

    @Test
    void loopbackVariantsAreAllowed() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("local");
        assertDoesNotThrow(() -> FixtureResetService.requireDevOnly(env,
            "jdbc:postgresql://127.0.0.1:5433/ledgerflow"));
        assertDoesNotThrow(() -> FixtureResetService.requireDevOnly(env,
            "jdbc:postgresql://[::1]:5432/ledgerflow"));
    }

    @Test
    void localPlusProdProfileIsRefused() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("local", "prod");
        assertThrows(IllegalStateException.class, () -> FixtureResetService.requireDevOnly(env,
            "jdbc:postgresql://localhost:5432/ledgerflow"));
    }

    @Test
    void neonUrlIsRefusedEvenOnLocalProfile() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("local");
        assertThrows(IllegalStateException.class, () -> FixtureResetService.requireDevOnly(env,
            "jdbc:postgresql://ep-xxx-pooler.neon.tech/ledgerflow?sslmode=require"));
    }
}
