# LedgerFlow — Merchant Settlement & Reconciliation Engine

A simulated payment-processor settlement system in **Java 17 / Spring Boot 4.2.1**,
backed by **PostgreSQL** with **Flyway** migrations.

> **Public rollout in progress:** features are landing daily through issues
> and pull requests. The design below describes the full core; check the
> open issues for what is landing next.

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

## The core idea

1. A merchant takes a simulated payment: `CREATED → AUTHORIZED → CAPTURED`.
2. Capture posts a **balanced double-entry journal entry** in the same DB
   transaction: e.g. ₹100 captured → Dr Processor Receivable ₹100 /
   Cr Merchant Payable ₹98 / Cr Fee Revenue ₹2 (2% fee).
3. Settlement groups a merchant's captured payments into an immutable batch
   and pays the net amount out.
4. An external statement CSV is imported and reconciled deterministically:
   exact matches auto-match; anything questionable becomes an exception for
   a human operator — never silently assigned.
5. Retries are safe: merchant-scoped **idempotency keys** with stored
   responses mean a retried request can never double-post, and reusing a
   key with a different body is a conflict.

Refunds post reversing entries; posted journal rows are never mutated.
Invalid lifecycle transitions (e.g. capture before authorize) are rejected.

## API and demo access

REST API under `/api/v1` (merchants, payments, settlements, reconciliation).
Demo credentials for local runs (HTTP Basic, demo only): `operator/operator` (writes),
`auditor/auditor` (read-only), `merchant/merchant`
(read-only). Roles are enforced in the backend, never only in the UI.

## Tests

```bash
# Unit tests (no Docker needed)
mvn test -Dtest='!LedgerFlowIntegrationTest'

# Integration tests against real Postgres (needs Docker)
mvn test -Dtest=LedgerFlowIntegrationTest
```

Design notes live in `docs/` — start with `docs/ARCHITECTURE.md`,
`docs/LEDGER_DESIGN.md` and `docs/TRANSACTION_LIFECYCLE.md`.
Measured performance evidence is in `docs/BENCHMARKS.md`; synthetic
fixture generation (seeded, with an independent oracle) is documented
in `docs/FIXTURES.md`, with hand-curated edge-case statement CSVs in
`data/fixtures/reconciliation-edge-cases/` and a walkthrough script
at `demo/fixture-walkthrough.sh` (see `docs/WALKTHROUGH.md`).
