# LedgerFlow — Operations

## Run it
```bash
docker compose up -d     # PostgreSQL 16 on localhost:5432
mvn spring-boot:run      # API on http://localhost:8080
bash demo/demo.sh        # end-to-end demo
```

## Configuration (environment variables)
| Variable | Default | Meaning |
| --- | --- | --- |
| `DB_URL` | `jdbc:postgresql://localhost:5432/ledgerflow` | JDBC URL |
| `DB_USER` / `DB_PASSWORD` | `ledgerflow` / `ledgerflow` | DB credentials |
| `ledgerflow.reconciliation.date-tolerance-days` | 2 | matching date tolerance |

Note: there is no fee or currency configuration knob. The 2% fee and
INR-only currency are frozen constants in `Money`.

## Health & verification
- Flyway migrates on startup; a failed migration stops the app (fail fast).
- Ledger integrity check: `LedgerService.findUnbalancedEntryRefs()` —
  should always be empty. Expose it as an admin endpoint before
  production use.
- Logs: `com.ledgerflow` at INFO; SQL at WARN.

## Backups & recovery
- Back up PostgreSQL with `pg_dump` on a schedule; the ledger is
  append-only, so point-in-time recovery is straightforward.
- Never hand-edit the ledger tables to "fix" a discrepancy: post a
  reversing entry and record the reason.

## Upgrades
- Schema changes go through new Flyway migrations (V4, V5, ...), never
  by editing V1–V3. Test `mvn flyway:migrate` from scratch and from the
  previous version before deploying.
