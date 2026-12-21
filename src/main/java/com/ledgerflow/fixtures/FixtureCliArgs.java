package com.ledgerflow.fixtures;

import java.time.LocalDate;

/**
 * Argument parsing for the fixture CLI. The documented command shape is
 * (SYNTHETIC_DATA §2):
 * <pre>
 * ./mvnw -DskipTests exec:java -Dexec.args="fixtures --seed 42 --tenants 3 --payments 10000"
 * </pre>
 * {@code --payments} only affects the load profiles; the hand-curated
 * profiles (smoke, demo, security, reconciliation-edge-cases) have fixed
 * payment sets. {@code --namespace} is the fixture namespace: tenant slugs
 * are {@code fx-&lt;namespace&gt;-&lt;tenant&gt;}, which is what makes a run
 * idempotent and what {@code fixtures reset} deletes.
 */
public record FixtureCliArgs(Command command, FixtureProfile profile, long seed, int tenants,
                             int payments, String namespace, LocalDate referenceDate,
                             String outPath) {

    public enum Command { FIXTURES, RESET }

    public static FixtureCliArgs parse(String[] args) {
        if (args == null || args.length == 0 || !"fixtures".equals(args[0])) {
            throw new IllegalArgumentException(
                "Usage: fixtures [--profile <name>] [--seed <n>] [--tenants <n>] [--payments <n>] "
                    + "[--namespace <name>] [--reference-date <yyyy-MM-dd>] [--out <path>] "
                    + "| fixtures reset [--namespace <name>]");
        }
        Command command = Command.FIXTURES;
        FixtureProfile profile = FixtureProfile.DEMO;
        long seed = 42;
        int tenants = 3;
        int payments = -1; // -1 = profile default
        String namespace = null;
        LocalDate referenceDate = LocalDate.now();
        String outPath = null;
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if ("reset".equals(arg) && i == 1) {
                command = Command.RESET;
            } else if ("--profile".equals(arg)) {
                profile = FixtureProfile.parse(next(args, ++i, "--profile"));
            } else if ("--seed".equals(arg)) {
                seed = Long.parseLong(next(args, ++i, "--seed"));
            } else if ("--tenants".equals(arg)) {
                tenants = Integer.parseInt(next(args, ++i, "--tenants"));
            } else if ("--payments".equals(arg)) {
                payments = Integer.parseInt(next(args, ++i, "--payments"));
            } else if ("--namespace".equals(arg)) {
                namespace = next(args, ++i, "--namespace");
            } else if ("--reference-date".equals(arg)) {
                referenceDate = LocalDate.parse(next(args, ++i, "--reference-date"));
            } else if ("--out".equals(arg)) {
                outPath = next(args, ++i, "--out");
            } else if ("--help".equals(arg) || "-h".equals(arg)) {
                throw new IllegalArgumentException("help");
            } else {
                throw new IllegalArgumentException("Unknown argument: " + arg);
            }
        }
        if (namespace == null || namespace.isBlank()) {
            namespace = profile.cliName();
        }
        if (payments < 0) {
            payments = profile.defaultPayments();
        }
        if (outPath == null || outPath.isBlank()) {
            outPath = "fixtures/manifests/" + profile.cliName() + "-seed-" + seed + ".json";
        }
        return new FixtureCliArgs(command, profile, seed, tenants, payments,
            namespace, referenceDate, outPath);
    }

    private static String next(String[] args, int i, String flag) {
        if (i >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[i];
    }
}
