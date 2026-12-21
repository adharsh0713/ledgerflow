package com.ledgerflow.fixtures;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Argument parsing for the fixture CLI (Phase 4, SYNTHETIC_DATA §2). */
class FixtureCliArgsTest {

    @Test
    void parsesTheDocExampleCommandShape() {
        // Exact shape from SYNTHETIC_DATA_AND_DEMO_SCENARIOS.md §2:
        // fixtures --seed 42 --tenants 3 --payments 10000
        FixtureCliArgs args = FixtureCliArgs.parse(
            new String[]{"fixtures", "--seed", "42", "--tenants", "3", "--payments", "10000"});
        assertEquals(FixtureCliArgs.Command.FIXTURES, args.command());
        assertEquals(42L, args.seed());
        assertEquals(3, args.tenants());
        assertEquals(10_000, args.payments());
        assertEquals(FixtureProfile.DEMO, args.profile());
    }

    @Test
    void profileFlagSelectsProfile() {
        FixtureCliArgs args = FixtureCliArgs.parse(
            new String[]{"fixtures", "--profile", "load-10k", "--seed", "7"});
        assertEquals(FixtureProfile.LOAD_10K, args.profile());
        assertEquals(7L, args.seed());
    }

    @Test
    void resetCommandParsesNamespace() {
        FixtureCliArgs args = FixtureCliArgs.parse(
            new String[]{"fixtures", "reset", "--namespace", "demo"});
        assertEquals(FixtureCliArgs.Command.RESET, args.command());
        assertEquals("demo", args.namespace());
    }

    @Test
    void unknownCommandIsRejected() {
        assertThrows(IllegalArgumentException.class,
            () -> FixtureCliArgs.parse(new String[]{"explode"}));
    }

    @Test
    void unknownProfileIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> FixtureCliArgs.parse(
            new String[]{"fixtures", "--profile", "no-such-profile"}));
    }

    @Test
    void defaultNamespaceIsTheProfileName() {
        FixtureCliArgs args = FixtureCliArgs.parse(new String[]{"fixtures", "--seed", "1"});
        assertEquals("demo", args.namespace());
        assertTrue(args.outPath().endsWith(".json"));
    }
}
