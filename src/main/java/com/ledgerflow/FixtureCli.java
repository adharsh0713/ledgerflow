package com.ledgerflow;

import com.ledgerflow.fixtures.FixtureCliArgs;
import com.ledgerflow.fixtures.FixtureManifest;
import com.ledgerflow.fixtures.FixtureResetService;
import com.ledgerflow.fixtures.FixtureService;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

import java.util.List;

/**
 * Fixture generator CLI entry point (SYNTHETIC_DATA §2).
 *
 * <p>Run with the documented command shape (from the project root):
 * <pre>
 * ./mvnw -DskipTests exec:java -Dexec.args="fixtures --seed 42 --tenants 3 --payments 10000"
 * </pre>
 * with {@code -Dspring.profiles.active=local} so the reset guard (and the
 * operator's own judgement) keeps fixture writes on a local database.
 * This is a non-web Spring context: it loads the same services as the web
 * app but starts no HTTP server and exposes no endpoint. Generation
 * refuses hosted database URLs; reset additionally requires the local or
 * test profile (see {@link FixtureResetService}).
 */
public class FixtureCli {

    public static void main(String[] args) {
        LedgerFlowApplication.applyDatabaseUrl();
        FixtureCliArgs parsed;
        try {
            parsed = FixtureCliArgs.parse(args);
        } catch (IllegalArgumentException e) {
            if ("help".equals(e.getMessage())) {
                System.out.println(usage());
                System.exit(0);
            }
            System.err.println("Error: " + e.getMessage());
            System.err.println(usage());
            System.exit(2);
            return;
        }
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(LedgerFlowApplication.class)
            .web(WebApplicationType.NONE)
            .run(args);
        int exitCode = 0;
        try {
            Environment env = ctx.getEnvironment();
            if (parsed.command() == FixtureCliArgs.Command.RESET) {
                FixtureResetService reset = ctx.getBean(FixtureResetService.class);
                List<String> deleted = reset.reset(parsed.namespace());
                System.out.println("Fixture reset: deleted " + deleted.size()
                    + " fixture tenant(s): " + deleted);
                System.out.println("Note: audit_logs rows survive the reset by design "
                    + "(append-only, V4 trigger); see docs/FIXTURES.md.");
            } else {
                FixtureService service = ctx.getBean(FixtureService.class);
                FixtureManifest manifest = service.generate(parsed);
                System.out.println("Fixture run complete: profile=" + manifest.profile()
                    + " seed=" + manifest.seed() + " namespace=" + manifest.namespace()
                    + " replayed=" + manifest.replayed());
                System.out.println("  tenants=" + manifest.totals().tenants()
                    + " merchants=" + manifest.totals().merchants()
                    + " payments=" + manifest.totals().payments()
                    + " capturedGrossPaise=" + manifest.totals().capturedGrossPaise()
                    + " feePaise=" + manifest.totals().feePaise()
                    + " netPayablePaise=" + manifest.totals().netPayablePaise());
                System.out.println("  ledgerBalanced=" + manifest.verification().ledgerBalanced()
                    + " paymentsFoundInDb=" + manifest.verification().paymentsFoundInDb()
                    + " settlementsMatchOracle=" + manifest.verification().settlementsMatchOracle()
                    + " statementsMatchOracle=" + manifest.verification().statementsMatchOracle());
                System.out.println("  manifest: " + parsed.outPath());
            }
        } catch (Exception e) {
            System.err.println("Fixture run FAILED: " + e.getMessage());
            exitCode = 1;
        } finally {
            ctx.close();
        }
        System.exit(exitCode);
    }

    static String usage() {
        return "Usage:\n"
            + "  fixtures [--profile <smoke|demo|load-10k|load-100k|security|reconciliation-edge-cases>]\n"
            + "           [--seed <n>] [--tenants <n>] [--payments <n>] [--namespace <name>]\n"
            + "           [--reference-date <yyyy-MM-dd>] [--out <path>]\n"
            + "  fixtures reset [--namespace <name>]\n"
            + "Run with -Dspring.profiles.active=local against a local PostgreSQL database.\n"
            + "Reset requires the local or test profile and refuses hosted databases.";
    }
}
