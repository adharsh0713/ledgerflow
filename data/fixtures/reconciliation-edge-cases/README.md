# Reconciliation edge-case statement files

Hand-curated CSVs for the `reconciliation-edge-cases` fixture profile
(SYNTHETIC_DATA §4). Pair with the profile's prerequisite payments —
generate them first:

```bash
./mvnw -DskipTests exec:java -Dspring.profiles.active=local \
  -Dexec.args="fixtures --profile reconciliation-edge-cases --seed 42"
```

That creates tenant `fx-edge-recon` with merchants `EDGE-A` and `EDGE-B`:

| Merchant | Payment ref | Amount (paise) | Status |
| --- | --- | --- | --- |
| EDGE-A | PAY-EDGE-001 | 10000 | CAPTURED |
| EDGE-A | PAY-EDGE-002 | 25000 | CAPTURED |
| EDGE-A | PAY-EDGE-003 | 30000 | CAPTURED |
| EDGE-A | PAY-EDGE-004 | 40000 | CAPTURED |
| EDGE-B | PAY-EDGE-001 | 10000 | CAPTURED |

Note the trap: `PAY-EDGE-001` exists under **both** merchants in the same
tenant, so any row referencing it has two internal candidates.

## Expected outcomes

Value dates are 2026-12-07 (the business date the files were written
for). Re-date `value_date` to the import day before importing on another
day: matching allows only ±2 days from the capture date, so a stale date
turns an exact match into a DATE_MISMATCH. `demo/fixture-walkthrough.sh`
stamps today's date into dated copies automatically.

Counts below are hand-derived from docs/RECONCILIATION_RULES.md and
asserted by `FixtureEdgeCasesTest` against the independent oracle
(`FixtureOracle.expectedImport`). The unmatched-internal spillover is the
part people miss: after matching rows, the completion scan adds an
UNMATCHED_INTERNAL exception for every other CAPTURED payment in the
tenant whose capture date falls in the file's value-date window
(±2 days) and whose reference is absent from the file.

| File | Rows | Matched | Exceptions | Breakdown |
| --- | --- | --- | --- | --- |
| `exact-match.csv` | 1 | 1 | 4 | 4× UNMATCHED_INTERNAL (PAY-EDGE-001 ×2, PAY-EDGE-003, PAY-EDGE-004) |
| `amount-mismatch.csv` | 1 | 0 | 5 | 1× AMOUNT_MISMATCH (PAY-EDGE-003: 29999 vs 30000) + 4× UNMATCHED_INTERNAL |
| `ambiguous.csv` | 1 | 0 | 4 | 1× AMBIGUOUS (PAY-EDGE-001 has two candidates) + 3× UNMATCHED_INTERNAL |
| `date-mismatch.csv` | 1 | 0 | 1 | 1× DATE_MISMATCH (value date 2026-11-27 is 10 days before capture); no spillover — the window [2026-11-25, 2026-11-29] contains no capture |
| `duplicate-row.csv` | 2 | — | — | Whole file rejected: duplicate `statement_ref` STMT-EDGE-DUP-1. Nothing is imported. |
| `malformed.csv` | 3 | — | — | Whole file rejected: non-integer amount, bad date, duplicate `statement_ref`. Nothing is imported. |
| `formula-injection.csv` | 4 | 0 | 9 | 4× UNMATCHED_EXTERNAL (PAY-EDGE-901..904 do not exist) + 5× UNMATCHED_INTERNAL. The `=`/`+`/`-`/`@` statement refs are stored as inert strings and never evaluated — LedgerFlow never executes spreadsheet formulas; the file is a test vector for downstream spreadsheet handling, where such cells must be treated as text. |

## Importing

```bash
curl -u "$LF_AUTH" -X POST http://localhost:8080/api/v1/reconciliation/imports \
  -F "file=@data/fixtures/reconciliation-edge-cases/exact-match.csv"
```

Imports run in the tenant selected by the caller's session/workspace
(the `fx-edge-recon` tenant; `LF_AUTH=user:password` for a local
account in that tenant — the seeded demo logins were removed in V10). Re-importing the
same file replays it (`replayed: true`) — see DEMO-015.
