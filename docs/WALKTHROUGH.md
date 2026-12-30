# LedgerFlow — Demo walkthrough (Phase 4, SYNTHETIC_DATA §6)

Script: `demo/fixture-walkthrough.sh`. Design doc: `docs/FIXTURES.md`.

## Status: NOT YET EXECUTED — read before citing

No run of this walkthrough has happened yet, and **no screenshots
exist**. The development environment blocks Java TCP connections
for the development session (see `docs/FIXTURES.md` §Status), so the generator could not
run here. Nothing below is an observed transcript: the values are the
oracle's expected values (unit-verified in `FixtureOracleTest`), and
the batchRef is random per run, so it cannot be named until a run
happens. Execute `demo/fixture-walkthrough.sh` on a permitted host
and replace this section with the real transcript, the real batchRef
and screenshots from the running build. Do not present the expected
values below as observed results.

## The named entities (fixed by the demo profile, seed 42)

| Entity | Name / reference |
| --- | --- |
| Tenant 1 | `fx-demo-acme` — "Acme Retail Group" (id in `fixtures/manifests/demo-seed-42.json`) |
| Tenant 2 | `fx-demo-northwind` — "Northwind Traders" |
| Tenant 3 | `fx-demo-orchid` — "Orchid Supplies" |
| Merchant | `ACME-RETAIL` (tenant `fx-demo-acme`) |
| Payments | `PAY-DEMO-001` 10000, `PAY-DEMO-002` 25000, `PAY-DEMO-003` 50000 — all CAPTURED |
| Settlement | merchant `ACME-RETAIL`, period = effective business date − 7 days .. effective business date; batchRef `STL-<date>-<random 8>` (read it from the manifest — it is random by design, see `SettlementService`) |
| Statement files | `statement-clean.csv` (3 rows, STMT-DEMO-1..3) and `statement-mismatch.csv` (3 rows, STMT-DEMO-9..11), generated in-memory by the CLI from the plan |
| Edge-case files | `data/fixtures/reconciliation-edge-cases/*.csv` (re-dated to the import day by the script) |

## Expected values (oracle — to be confirmed by the first real run)

- `ACME-RETAIL` ledger after settlement + payout: payable **0**;
  entries: capture 85000, settlement 83300, payout 83300.
- Settlement: gross 85000, fee 1700, net **83300**, 3 items; payout
  **83300 SUCCEEDED** (one attempt).
- Clean statement import: matched **3**, exceptions **0**.
- Mismatch statement import: matched **1** (PAY-DEMO-001 re-matches),
  exceptions **3** (AMOUNT_MISMATCH on PAY-DEMO-002, UNMATCHED_EXTERNAL
  on PAY-999, UNMATCHED_INTERNAL on PAY-DEMO-003).
- Demo totals: 10 payments, captured gross 232000, fee 4640, refunded
  30000, net payable **197960**.
- Edge cases: see `data/fixtures/reconciliation-edge-cases/README.md`
  for the per-file expected counts.

## Dates

The effective business date is `max(--reference-date, today)` — the
run date, by default. On 2026-12-07 the settlement period is
2026-11-30 .. 2026-12-07 and statement value dates are 2026-12-07.
On another day, replace those dates with the run date; the manifest
records `effectiveBusinessDate`, and the script prints the actual
period and batchRef.

## Screenshots

None yet. When the walkthrough is executed, capture: (1) the operator
console Overview tab in the `fx-demo-acme` workspace, (2) the
ACME-RETAIL ledger view, (3) the Exceptions tab after the mismatch
import. Screenshots must be from the actually running build and must
not contain secrets (there are no demo logins any more — V10 replaced
them with per-visitor sandboxes; no real credentials exist in this
project).
