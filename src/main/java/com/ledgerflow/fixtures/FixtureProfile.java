package com.ledgerflow.fixtures;

/** Fixture profiles (SYNTHETIC_DATA §4). CLI names are the documented profile names. */
public enum FixtureProfile {
    SMOKE("smoke", 3),
    DEMO("demo", 10),
    LOAD_10K("load-10k", 10_000),
    LOAD_100K("load-100k", 100_000),
    SECURITY("security", 4),
    RECONCILIATION_EDGE_CASES("reconciliation-edge-cases", 5);

    private final String cliName;
    private final int defaultPayments;

    FixtureProfile(String cliName, int defaultPayments) {
        this.cliName = cliName;
        this.defaultPayments = defaultPayments;
    }

    public String cliName() {
        return cliName;
    }

    public int defaultPayments() {
        return defaultPayments;
    }

    public static FixtureProfile parse(String raw) {
        for (FixtureProfile p : values()) {
            if (p.cliName.equalsIgnoreCase(raw)) {
                return p;
            }
        }
        throw new IllegalArgumentException("Unknown fixture profile: " + raw
            + " (expected one of smoke, demo, load-10k, load-100k, security, reconciliation-edge-cases)");
    }
}
