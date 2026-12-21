# LedgerFlow — Synthetic data and demo scenarios (Phase 4)

Source doc: `SYNTHETIC_DATA_AND_DEMO_SCENARIOS.md`. Audit section:
11 Done / 19 Partial / 25 Missing / 1 Contradicted of 56 items (the
Missing items are the checklist this phase closes; DEMO-016's
Contradicted row is closed by the Phase 1 tenant work plus the
`security` profile and `FixtureIntegrationTest` below).

## What exists now

| Piece | Location |
| --- | --- |
| Generator CLI | `src/main/java/com/ledgerflow/FixtureCli.java` (main), `fixtures/` package |
| Deterministic planner | `fixtures/FixturePlan.java` |
| Independent oracle | `fixtures/FixtureOracle.java` |
| Manifest (JSON) | written by `fixtures/FixtureService.java` to `fixtures/manifests/<profile>-seed-<seed>.json` |
| Dev-only reset | `fixtures/FixtureResetService.java` (CLI only, no endpoint) |
| Edge-case CSVs | `data/fixtures/reconciliation-edge-cases/` (+ `README.md` with expected counts) |
| Walkthrough | `demo/fixture-walkthrough.sh`, `docs/WALKTHROUGH.md` |
| Tests | `src/test/java/com/ledgerflow/fixtures/` (6 test classes) |

No new migration was needed (V8: none). The generator works with the
existing V1–V7 tables through the existing services.

## Running it

Prereqs: local PostgreSQL, JDK 17 + Maven via `~/workspace/tools/env.sh`
(the sandbox has no system java/mvn). The exact command shape from the
source doc §2:

```bash
source ~/workspace/tools/env.sh
export DB_URL=jdbc:postgresql://localhost:5432/ledgerflow_fixtures
export DB_USER=ledgerflow DB_PASSWORD=ledgerflow
./mvnw -Dspring.profiles.active=local -DskipTests exec:java \
  -Dexec.args="fixtures --seed 42 --tenants 3 --payments 10000"
```

Notes on the command:

- `./mvnw` in this repo is a thin shim that delegates to the installed
  `mvn` (there is no Maven Wrapper jar — the sandbox is offline for
  Maven itself). On Windows use `mvn` with the same arguments.
- `mvn -o` (offline) needs the exec plugin in the local repo. It is
  not in the default repo: `exec-maven-plugin:3.5.0` plus its exact
  dependencies were fetched with curl from Maven Central into
  `~/.m2/repository` (same approach as the Phase 0 surefire repair and
  the Phase 3 JaCoCo fetch). Fetched 2026-12-06:
  `exec-maven-plugin:3.5.0`, `plexus-utils:4.0.2`,
  `plexus-xml:3.0.1` (+ parent `plexus:18`), `commons-exec:1.4.0`
  (+ parent `commons-parent:65`), `maven-resolver-util:1.4.1`,
  `maven-resolver-api:1.4.1` (+ parent `maven-resolver:1.4.1`),
  `asm:9.7.1`, `asm-commons:9.7.1`, `asm-tree:9.7.1`
  (+ parent `ow2:1.5.1`), `maven-model:3.6.3`,
  `maven-compat:3.6.3` (+ parent `maven:3.6.3`),
  `junit-bom:5.11.0`, `mojo-parent:86` (parent pom of the plugin).
  Offline prefix resolution also needs the local metadata files
  `~/.m2/repository/org/codehaus/mojo/{maven-metadata-local.xml,
  exec-maven-plugin/maven-metadata-local.xml}` (created by hand;
  without them `mvn exec:java` fails with "No plugin found for
  prefix 'exec'"). The plugin is declared in `pom.xml` with
  `mainClass=com.ledgerflow.FixtureCli`.
- `-Dspring.profiles.active=local` is required for `fixtures reset`
  (see below). Generation itself only refuses hosted database URLs.
- `DB_URL` must point at a local/test database. Generation refuses
  any URL containing `neon.tech`, `antideploy` or `amazonaws.com`;
  reset refuses those too, and refuses unless the active profile is
  `local` or `test`.

## Profiles

`--profile` (default `demo` when `--seed` is given without a profile;
`--seed` defaults to 42; `--tenants` defaults to 3; `--payments`
defaults to the profile default and only affects the load profiles).

| Profile | Tenants / merchants / payments | What it is for |
| --- | --- | --- |
| `smoke` | 1 tenant (`fx-smoke-default`), 1 merchant (`SMOKE-RETAIL`), 3 captured payments (10000/25000/50000), clean statement 3/3, settlement net 83300 | Proves the end-to-end paths |
| `demo` | 3 tenants, 4 merchants, 10 payments (see below) | The walkthrough dataset |
| `load-10k` | `--tenants` (default 3) tenants × 2 merchants, 10,000 payments from `Random(seed)` | Fixed-seed benchmark dataset |
| `load-100k` | same shape, 100,000 payments | Fixed-seed benchmark dataset |
| `security` | 2 tenants (`fx-security-acme-corp`, `fx-security-acme-corp-2`) with the same display name, merchant name, merchant email and payment ref `PAY-SEC-001` (10000 vs 10001 paise) | Exposes weak tenant scoping |
| `reconciliation-edge-cases` | 1 tenant (`fx-edge-recon`), merchants `EDGE-A`/`EDGE-B` sharing payment ref `PAY-EDGE-001` | Prerequisite payments for the hand-curated CSVs |

### Demo profile (hand-verified golden numbers)

Tenant `fx-demo-acme` ("Acme Retail Group"):

- Merchant `ACME-RETAIL`: PAY-DEMO-001/002/003 — 10000/25000/50000,
  all captured. Clean statement matches 3/3, 0 exceptions. Settlement
  (period = effective business date − 7 days .. effective business
  date): gross 85000, fee 1700, net **83300**, 3 items; then one
  successful simulated payout of **83300** (DEMO-010 golden).
- Merchant `ACME-ONLINE`: PAY-DEMO-004 20000 fully refunded (fee
  reversed 400), PAY-DEMO-005 15000 captured. Settlement net **14700**.
- Mismatch statement: PAY-DEMO-001 re-matches, PAY-DEMO-002 is 1 paise
  short (AMOUNT_MISMATCH), PAY-999 has no payment
  (UNMATCHED_EXTERNAL), PAY-DEMO-003 is captured but absent from the
  file (UNMATCHED_INTERNAL) → matched 1, exceptions 3.

Tenant `fx-demo-northwind`: `NORTHWIND-1`, PAY-NW-001 40000 captured,
PAY-NW-002 60000 with a 10000 partial refund (fee reversed 200).
Settlement: gross 100000, fee 2000, refund (net) 9800, net **88200**.

Tenant `fx-demo-orchid`: `ORCHID-1`, PAY-OR-001 5000 authorised only,
PAY-OR-002 9000 voided, PAY-OR-003 12000 captured. Settlement net
**11760**.

Demo totals: 10 payments, captured gross 232000, fee 4640, refunded
30000 (fee reversed 600), net payable **197960**
(83300 + 14700 + 88200 + 11760). All of these are literals in
`FixtureOracleTest` / `FixturePlanTest` and in the manifest the run
writes; the run fails loudly if the live totals differ from the oracle.

### Load profiles

Amounts are `(100 + Random(seed).nextInt(900)) * 100` paise
(10000–99900); outcomes are 80% captured, 10% authorised-only,
5% voided, 5% split as partial refund (25% of the capture) / full
refund. No statements or settlements are generated for load profiles:
they are volume datasets for the import/ledger paths, not golden
scenarios. Generation goes through the same per-payment service calls
(create → authorise → capture/refund), so 10k payments is tens of
thousands of transactions and takes minutes locally; 100k is authored
and compile-checked but was not run in this phase (see Status below).

### Determinism and dates

- Same profile + seed + reference date → same plan (amounts, refs,
  outcomes). `FixturePlanTest` asserts `plan(seed 42) == plan(seed 42)`
  and `plan(seed 42) != plan(seed 43)` for the load profile.
- Payments are captured at generation time (the injected `Clock`,
  system UTC), so any date that must include those captures uses the
  **effective business date** `max(referenceDate, today)`: statement
  value dates and the settlement period end. The manifest records both
  `referenceDate` (requested) and `effectiveBusinessDate` (used).
  Amounts, counts and refs are identical for any run date.
- `--reference-date` defaults to today.

## How generation works (and what it never does)

`FixtureService.generate()` drives the plan **through the app's own
service layer** — `TenantAdminService`, `MerchantService`,
`PaymentService`, `SettlementService`, `PayoutService`,
`ReconciliationService` — as a trusted system caller (no authenticated
principal; the tenant is pinned per tenant via `TenantContextHolder`).
Every fixture row therefore obeys the same rules as a real request:
balanced ledger postings, idempotency, tenant scoping, the
maker-checker refund threshold (all fixture refunds are below it),
settlement eligibility and reconciliation matching. No row is
hand-written into a table.

Idempotency: a run is keyed by its fixture namespace (default: the
profile name). Tenant slugs are `fx-<namespace>-<tenant>` and every
service call uses an `fx-<namespace>-…` idempotency key, so re-running
the same profile + seed + namespace reuses what the first run created
(the manifest is marked `replayed: true`) instead of colliding on
unique constraints. To start clean, reset first (below).

The generator also grants the seeded demo operator (`operator`) an
`OPERATIONS_MANAGER` membership in each fixture tenant, so fixture
workspaces are visible in the console/API after login. Without this,
fixture data would be reachable only by the CLI's system caller.

## The oracle and the manifest

`FixtureOracle` recomputes every expected value from the **planned**
payment list with plain integer-paise arithmetic written in that class.
It never calls the production service layer, never calls
`Money`, and never reads the database. The 2% half-up fee is re-derived
as `(amount * 2 + 50) / 100` from `docs/ACCOUNTING_POLICY.md`, and the
matching rules are a second implementation of
`docs/RECONCILIATION_RULES.md` (including the per-file duplicate-match
rule and the completion scan's UNMATCHED_INTERNAL window). Agreement
between the oracle and the running app is therefore evidence, not a
tautology. The demo/smoke literals are additionally hand-computed in
`FixtureOracleTest`.

The manifest (`fixtures/manifests/<profile>-seed-<seed>.json`) records:
`generatorName`/`generatorVersion` (`ledgerflow-fixture-generator`/`1`),
`seed`, `profile`, `namespace`, `referenceDate`,
`effectiveBusinessDate`, `generatedAt`, `replayed`, per-tenant /
per-merchant expected totals, per-merchant settlement (batchRef, period,
gross/fee/refund/net, itemCount, payout amount/status) and per-statement
observed matched/exception counts with the oracle's expected
`exceptionsByType` breakdown, plus a `verification` block:
`ledgerBalanced` (from `LedgerService.findUnbalancedEntryRefs()`),
`paymentsFoundInDb` (real repository counts, not planned numbers),
`settlementsMatchOracle`, `statementsMatchOracle`. **The run throws
instead of writing a manifest if any golden check fails** — a manifest
on disk is a passing run.

## Reset (development only)

```bash
./mvnw -Dspring.profiles.active=local -DskipTests exec:java \
  -Dexec.args="fixtures reset --namespace demo"
# or reset every fixture namespace:
./mvnw -Dspring.profiles.active=local -DskipTests exec:java \
  -Dexec.args="fixtures reset"
```

- There is **no reset endpoint** and no production-profile path.
- It refuses unless the active profile is `local` or `test`, and
  refuses any hosted database URL. The guard is unit-tested
  (`FixtureResetGuardTest`: no profile, `prod`, and a Neon URL are all
  refused).
- It deletes every tenant whose slug starts with `fx-` (or
  `fx-<namespace>-`) and all of its tenant-owned rows, children first.
  Deletes run one tenant at a time with the tenant pinned, because the
  RLS policies match `tenant_id = app.tenant_id` and an unpinned
  delete would silently match zero rows.
- `audit_logs` rows are **not** deleted: V4's
  `trg_audit_logs_immutable` trigger forbids UPDATE/DELETE on audit
  rows (append-only by design). The audit trace of deleted fixture
  activity survives the reset; that is intentional.

## Status (2026-12-06, end of Phase 4 work)

Verified in this sandbox:

- Unit tests: **132 run, 0 failures** (was 99; +33 new:
  `FixtureOracleTest` 6, `FixturePlanTest` 6, `FixtureCliArgsTest` 6,
  `FixtureResetGuardTest` 5, `FixtureEdgeCasesTest` 7,
  `FixtureServiceTest` 3 — the last verifies orchestration against
  mocked services, including the oracle-mismatch failure and the
  replay path that skips existing payments).
- `mvn test-compile -o` green, including `FixtureIntegrationTest`.
- The exec plugin runs for real: `./mvnw … exec:java
  -Dexec.args="fixtures --profile bogus"` fails fast with the usage
  text (exit 2, before any database touch).

**NOT verified — blocked in this sandbox, not by the code:**

- The generator has **not** been run against a real database here.
  In the development environment used for Phase 4, Java TCP
  connections to the local PostgreSQL were blocked, so the CLI
  failed at Flyway's first connection even though the database
  itself was up (Python/psql reached it fine; the
  `ledgerflow_fixtures` scratch DB exists, owned by `ledgerflow`).
  The first real run must happen on a host where the JVM can reach
  the database directly, or in CI.
- Consequently: no manifest has been produced by a real run yet, the
  `demo`/`load-10k` profiles have not been executed, the walkthrough
  (`docs/WALKTHROUGH.md`) has not been executed, and **no screenshots
  exist** — none were faked. The walkthrough script and the expected
  values in it come from the oracle (unit-verified), not from an
  observed run, and are labelled as such.
- `FixtureIntegrationTest` (Testcontainers) is authored, not executed:
  no Docker in the sandbox — same standing limitation as the Phase
  1–3 integration tests.

## Still open after Phase 4

- First live generator run (smoke, then demo) on a permitted host,
  with the manifest committed as the golden record; then the
  walkthrough executed and screenshots taken from the running build.
- `load-10k` run (minutes locally) and `load-100k` run; the latter
  may need batching work if the per-payment service-call path is too
  slow — measure before optimising.
- DEMO-005/DEMO-009 concurrent cases remain integration-test-only
  (existing `ReliabilityIntegrationTest`); the generator does not
  script concurrency.
- DEMO-010's payout golden is covered for the demo Acme settlement
  (one successful simulated payout); a failed-then-retried payout
  is covered by `ReliabilityIntegrationTest`, not by a fixture.
- The `security` profile's cross-tenant read is asserted in
  `FixtureIntegrationTest` (DEMO-016 at the service layer); the
  profile itself only stages the confusingly-similar data.
