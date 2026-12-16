# LedgerFlow — Merchant Settlement & Reconciliation Engine

A simulated payment-processor settlement system in **Java 17 / Spring Boot 3**,
backed by **PostgreSQL** with **Flyway** migrations.

**What it is:** a transactionally correct financial ledger + deterministic
merchant settlement + CSV reconciliation engine, using synthetic data.

**What it is NOT:** a real payment gateway, a replacement for a bank or card
network, an application handling real card credentials, or a production
financial institution. **Not PCI DSS certified.** No real card numbers, CVVs
or credentials anywhere in this codebase.

## Money rules

- Single currency: **INR**. All money is integer **paise** (`long`).
  Never `float`/`double`.
- Fee: **2% of captured amount, rounded half-up to the paise**.

## Quick start

```bash
# 1. PostgreSQL 16 (needs Docker)
docker compose up -d

# 2. Run the app (Flyway migrates the schema on startup)
mvn spring-boot:run

# 3. Health check
curl http://localhost:8080/actuator/health
```

Configuration comes from environment variables with local defaults:
`DB_URL`, `DB_USER` and `DB_PASSWORD` point at the Compose database by
default, and a platform `DATABASE_URL` is converted to JDBC form at startup.

## Schema

Flyway migrations under `src/main/resources/db/migration/`:

- `V1__init.sql` — merchants, payments and attempts, ledger accounts and
  journal entries/lines, settlement batches/items, statement imports/lines,
  reconciliation matches/exceptions, idempotency records, audit logs
- `V2__seed_chart_of_accounts.sql` — Processor Receivable, Merchant Payable,
  Fee Revenue, Settlement Clearing
- `V3__indexes.sql` — indexes on the main query paths

Migrations are append-only: schema changes land as new versions, never by
editing V1–V3.

## Status

Foundation landed: build, configuration, schema and health endpoint.
The double-entry ledger core and payment lifecycle are next.
