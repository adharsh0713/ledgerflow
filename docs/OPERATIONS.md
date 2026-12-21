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
| `ledgerflow.fee.percent` | 2 | fee percent (code constant in `Money`) |
| `ledgerflow.reconciliation.date-tolerance-days` | 2 | matching date tolerance |
| Hikari `maximum-pool-size` / `minimum-idle` / `connection-timeout` | 10 / 2 / 5000 ms | see Degraded mode below; do not set the pool to 1 (breaks startup) |
| Hibernate JDBC batching | `batch_size: 50`, `order_inserts`, `order_updates`, `batch_versioned_data` | batched import inserts (Phase 3) |
| Multipart `max-file-size` / `max-request-size` | 20 MB / 20 MB | a 100k-row statement CSV is ~12 MB (Phase 3) |

## Health & verification
- Flyway migrates on startup; a failed migration stops the app (fail fast).
- Ledger integrity check: `LedgerService.findUnbalancedEntryRefs()` —
  should always be empty. Expose it as an admin endpoint before
  production use.
- Logs: `com.ledgerflow` at INFO; SQL at WARN.

## Degraded mode (pool exhaustion, Phase 3)
- Hikari: `maximum-pool-size: 10`, `minimum-idle: 2`,
  `connection-timeout: 5000` ms (`application.yml`).
- When the pool cannot hand out a connection within 5 s, the request
  fails with **503** and code `POOL_EXHAUSTED`
  (`GlobalExceptionHandler.handlePoolExhaustion`), with the message
  "Service temporarily unavailable: the database connection pool is
  exhausted; retry shortly". Any other transaction-creation failure
  is still a 500. Verified live 2026-12-06: 200 concurrent ledger
  requests against a 2-connection pool returned 149×200 and
  35×503 `POOL_EXHAUSTED` (plus 16×401 from the session filter —
  see LIMITATIONS.md). Do **not** set the pool to 1: Flyway and the
  EntityManagerFactory contend for the single connection at startup
  and the app fails to boot (measured 2026-12-06).
- What to do when 503s appear: check `pg_stat_activity` for long
  transactions and for connection leaks; the pool is small on purpose
  (free-tier Neon). Do not raise `maximum-pool-size` above what the
  database allows; instead find the slow query (see BENCHMARKS.md).

## Backups & recovery
- Back up PostgreSQL with `pg_dump` on a schedule; the ledger is
  append-only, so point-in-time recovery is straightforward.
- Never hand-edit the ledger tables to "fix" a discrepancy: post a
  reversing entry and record the reason.

## Upgrades
- Schema changes go through new Flyway migrations (V4, V5, ...), never
  by editing V1–V3. Test `mvn flyway:migrate` from scratch and from the
  previous version before deploying.
