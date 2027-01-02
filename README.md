# LedgerFlow

**Merchant settlement and reconciliation engine** — a simulated payment
processor with a balanced double-entry ledger, deterministic settlement
batches, and CSV statement reconciliation.

[![CI](https://github.com/adharsh0713/ledgerflow/actions/workflows/ci.yml/badge.svg)](https://github.com/adharsh0713/ledgerflow/actions/workflows/ci.yml)
![Java 17](https://img.shields.io/badge/Java-17-orange)
![Spring Boot 4.2.1](https://img.shields.io/badge/Spring%20Boot-4.2.1-brightgreen)
![PostgreSQL 16](https://img.shields.io/badge/PostgreSQL-16-blue)

> LedgerFlow is a simulation. All money is synthetic, held in integer
> paise, and nothing here moves real funds. It is not a payment gateway,
> a bank, or a PCI DSS certified system, and it contains no real card
> numbers or credentials.

![LedgerFlow console overview with server-side aggregates](docs/assets/console-overview.png)

## Live demo

**https://ledgerflow.antideploy.app**

Click **Try the demo**: it creates a private sandbox workspace just
for you — sample merchants, payments across states, a settlement
batch and a statement import with exceptions to resolve — and signs
you into the full console as operations manager. There is no shared
demo login and no password to type; your sandbox is isolated from
every other visitor and **expires after 24 hours**, when it is
deleted.

The live deployment can lag this repository: features land here through
issues and pull requests first, and deploys are manual, so the sandbox
above is available on the deployment only once this change is deployed.
The demo runs on a free tier that sleeps when idle, so the first load
can take **20–60 seconds** to wake. That is the cold start, not an
outage.

## How it works

1. A merchant takes a simulated payment:
   `CREATED → AUTHORIZED → CAPTURED`.
2. Capture posts a **balanced double-entry journal entry** in the same
   database transaction. ₹100 captured posts
   Dr Processor Receivable ₹100 / Cr Merchant Payable ₹98 /
   Cr Fee Revenue ₹2 — a fixed **2% fee**, rounded half-up to the paise.
3. Settlement groups a merchant's captured payments into an immutable
   batch with gross, fees, refunds, and net payable. Building a batch
   does not pay it out; the simulated payout is a separate, explicit step.
4. An external statement CSV is imported and **reconciled
   deterministically**: exact matches auto-match, and anything
   questionable becomes an exception for a human operator — never
   silently assigned.
5. Retries are safe. **Idempotency keys** with stored responses mean a
   retried request returns the original result instead of double-posting.

![Settlement batches with signed fee and refund lines and separate payout status](docs/assets/console-settlements.png)

## Engineering properties

| Property | How it is enforced |
| --- | --- |
| Balanced ledger | Every journal entry's debits equal its credits; posted entries are immutable (database triggers, V8), corrections are new entries |
| Integer money | INR only, `long` paise everywhere, never floating point ([ADR 0001](docs/adr/0001-money-as-integer-paise.md)) |
| Idempotency | Merchant-scoped keys, stored responses, body-hash conflict detection (`409` on key reuse with a different body) |
| Tenant isolation | Tenant-scoped queries, PostgreSQL row-level security as defence in depth, merchant viewers restricted to assigned merchants |
| Deterministic settlement | Same inputs produce the same batch; preview creates nothing |
| Deterministic reconciliation | Exact-match rules only; mismatches raise typed exceptions ([rules](docs/RECONCILIATION_RULES.md)) |
| Maker-checker | Above-threshold refunds and adjustments need a different approver |
| Authentication | DB-backed cookie sessions with CSRF tokens, optional TOTP MFA (required for platform admins), rate limiting, account lockout |
| Audit trail | Append-only audit log for money-moving and administrative actions |
| Outbox | Transactional outbox with a retrying worker for notifications |
| Concurrency | Pessimistic locking plus optimistic `@Version` checks on money paths |

## Architecture

```mermaid
flowchart LR
    Browser["Browser console<br/>(static HTML/CSS/JS, light + dark)"]
    API["Spring Boot API<br/>/api/v1, cookie sessions + CSRF"]
    Services["Domain services<br/>payments · ledger · settlement<br/>reconciliation · idempotency · auth"]
    DB[("PostgreSQL 16<br/>Flyway V1–V10, RLS")]
    Outbox["Outbox worker<br/>retries with backoff"]

    Browser --> API --> Services --> DB
    Services --> Outbox --> DB
```

| Layer | Choice |
| --- | --- |
| Language / runtime | Java 17 |
| Framework | Spring Boot 4.2.1 (Web, Data JPA, Security, Actuator) |
| Database | PostgreSQL 16, Flyway migrations V1–V10 |
| Frontend | Static HTML/CSS/JS served by the app, no build step |
| Tests | JUnit 5, Testcontainers (real PostgreSQL) |
| CI/CD | GitHub Actions; manual, gated deploy to Antideploy |

## Verified numbers

Measured, with the workload stated. Full detail in
[docs/BENCHMARKS.md](docs/BENCHMARKS.md) and
[docs/TEST_PLAN.md](docs/TEST_PLAN.md).

| Claim | Evidence |
| --- | --- |
| **440+ tests, 0 failures** — unit plus Testcontainers integration against real PostgreSQL | GitHub Actions CI on every push and pull request (badge above) |
| **10,000-row statement import: 3.80 s median**, ~130× faster than the original ~499 s, identical match/exception counts | [BENCHMARKS.md](docs/BENCHMARKS.md) |
| **k6 p95 231 ms** for create + authorize + capture | 10 virtual users, 1 minute, 770 requests, paced ~1 payment / 2 s / VU |

## Quick start

Prerequisites: Java 17, Maven, Docker (for PostgreSQL and integration tests).

```bash
# 1. PostgreSQL
docker compose up -d

# 2. Full test suite — unit + Testcontainers integration (needs Docker)
mvn test

# 3. Run the app (console + API on http://localhost:8080)
mvn spring-boot:run
```

<details>
<summary>Unit tests only (no Docker)</summary>

```bash
mvn test -Dtest='!LedgerFlowIntegrationTest,!TenantIsolationIntegrationTest,!ReliabilityIntegrationTest,!PerformanceIntegrationTest,!FixtureIntegrationTest,!LedgerImmutabilityIntegrationTest,!MfaLockoutIntegrationTest,!SandboxIntegrationTest'
```

</details>

### Demo walkthrough

```bash
bash demo/demo.sh
```

Starts a demo sandbox (no credentials needed), then inside it creates
a merchant, runs three payments through authorize and capture, builds
a settlement, imports a statement, reconciles it, shows the exception
queue, then re-imports the same file to prove idempotency. The script
is rerunnable. Sample statements (clean, mismatch, malformed) live in
[`data/samples/`](data/samples/).

Statement CSV format — the header is exact:

```csv
statement_ref,payment_ref,amount_paise,currency,value_date
```

## API overview

Base path `/api/v1`. Writes are operator-role only; auditors and
merchant viewers are read-only. Write operations accept an
`Idempotency-Key` header. Full contract, roles, and error shape:
[docs/API.md](docs/API.md).

| Area | Endpoints |
| --- | --- |
| Auth & sessions | `POST /auth/login` · `/auth/logout` · `/auth/forgot-password` · `/auth/reset-password`, `GET /me` · `/workspaces`, `POST /auth/workspace`, `GET/DELETE /auth/sessions`, MFA challenge/enrol/verify |
| Overview | `GET /overview/aggregates` — server-side totals, counts by state, payable balance |
| Merchants | `POST /merchants`, `GET /merchants`, `GET /merchants/{id}`, `GET /merchants/{id}/ledger` |
| Payments | `POST /payments`, `GET /payments` · `/payments/{id}` · `/payments/timeline`, `POST /payments/{id}/authorize` · `/capture` · `/refund` · `/void` |
| Settlements | `GET /settlements` (keyset-paginated list), `POST /settlements` · `/settlements/preview`, `GET /settlements/{id}`, `POST/GET /settlements/{id}/payouts`, `POST /settlements/{id}/payouts/abandon` |
| Reconciliation | `POST /reconciliation/imports` (multipart CSV), `GET /reconciliation/imports` (list), `GET /reconciliation/imports/{id}`, `GET /reconciliation/exceptions`, `POST /reconciliation/exceptions/{id}/resolve` |
| Approvals & adjustments | `POST /refunds/approvals/{id}/approve` · `/reject`, `POST/GET /adjustments` |
| Tenant admin | `GET/POST /tenants/{id}/…` — members, invitations, merchants, plan, API credentials, audit events, reports |
| Platform | `GET /platform/tenants` · `/platform/health` · `/platform/audit` (platform roles) |
| Health | `GET /actuator/health` — the only actuator endpoint exposed |

Tenant roles: `TENANT_OWNER`, `TENANT_ADMIN`, `OPERATIONS_MANAGER`,
`OPERATIONS_OPERATOR`, `RECONCILIATION_OPERATOR`, `AUDITOR`,
`MERCHANT_VIEWER`, plus platform roles `PLATFORM_ADMIN` and
`PLATFORM_SUPPORT`.

## Security and limitations

- Security controls and known open items:
  [SECURITY.md](docs/SECURITY.md)
- Known limitations, stated plainly:
  - Simulator scope: no real payment gateway, bank payout, or card
    data; single currency (INR); refunds after settlement are
    rejected in v1.
  - Email is log-only by default (`ledgerflow.mail.provider=log`
    records sends and delivers nothing); real delivery needs SMTP
    configured.
  - Tenant isolation relies on tenant-scoped queries with
    PostgreSQL row-level security as defence in depth, not as the
    only barrier.
  - CORS is still wildcard (`allowCredentials=false`); tighten to
    an exact origin before any real use.
  - There are no demo credentials: the seeded demo accounts were
    disabled in V10 and the demo is a per-visitor sandbox tenant
    (24 h TTL, creation rate limit, row caps — see
    [SECURITY.md](docs/SECURITY.md)).
- Supply chain: pinned dependencies, CycloneDX SBOM in
  [`sbom/`](sbom/), secret scanning over worktree and history in CI —
  [SUPPLY_CHAIN.md](docs/SUPPLY_CHAIN.md)

## CI/CD

- **CI** on every push and pull request: full test suite (unit +
  Testcontainers integration), Docker image build, and a gitleaks
  secret scan over the worktree and full history.
- **CD** is manual only: a human dispatches the deploy workflow, types
  `DEPLOY` to confirm, the full suite re-runs on the exact commit, and
  only then does it deploy and health-check. Nothing deploys on push.

Details: [docs/CI_CD.md](docs/CI_CD.md).

## Documentation

| Document | Contents |
| --- | --- |
| [ARCHITECTURE.md](docs/ARCHITECTURE.md) | System design and component boundaries |
| [DOMAIN_MODEL.md](docs/DOMAIN_MODEL.md) | Entities, states, and invariants |
| [ACCOUNTING_POLICY.md](docs/ACCOUNTING_POLICY.md) | Money rules with worked examples |
| [LEDGER_DESIGN.md](docs/LEDGER_DESIGN.md) | Double-entry design and immutability |
| [TRANSACTION_LIFECYCLE.md](docs/TRANSACTION_LIFECYCLE.md) | Payment, settlement, and payout states |
| [RECONCILIATION_RULES.md](docs/RECONCILIATION_RULES.md) | Matching rules and exception types |
| [DATABASE_DESIGN.md](docs/DATABASE_DESIGN.md) | Schema, constraints, indexes, RLS |
| [API.md](docs/API.md) | Full API contract |
| [SECURITY.md](docs/SECURITY.md) | Security model, controls, and known open items |
| [TEST_PLAN.md](docs/TEST_PLAN.md) · [BENCHMARKS.md](docs/BENCHMARKS.md) | Test strategy, coverage, measured performance |
| [OPERATIONS.md](docs/OPERATIONS.md) · [BACKUP.md](docs/BACKUP.md) | Run, configure, health, backup and restore |
| [CI_CD.md](docs/CI_CD.md) | GitHub Actions CI and manual CD |
| [FIXTURES.md](docs/FIXTURES.md) · [WALKTHROUGH.md](docs/WALKTHROUGH.md) | Synthetic data generator and demo walkthrough |
| [OUTBOX.md](docs/OUTBOX.md) · [RETRY_POLICY.md](docs/RETRY_POLICY.md) | Outbox worker and retry semantics |
| [docs/adr/](docs/adr/) | Architecture decision records |
| [PRD.md](docs/PRD.md) | Product requirements |

## Project layout

```
src/main/java/com/ledgerflow/
  config/        security, sessions, CSRF, CORS
  domain/        entities, Money, payment states
  dto/           request/response DTOs (no mass assignment)
  repository/    Spring Data JPA, tenant-scoped
  security/      tenant context, authorization, merchant scope, rate limits
  service/       payments, ledger, settlement, reconciliation,
                 idempotency, auth, adjustments, payout, outbox
  web/           REST controllers under /api/v1
  fixtures/      synthetic data generator CLI
src/main/resources/
  db/migration/  Flyway V1–V10 (schema, seed, indexes, tenancy,
                 reliability, performance, immutability, MFA, sandbox)
  static/        console, login, landing (light + dark)
src/test/java/   unit tests + 8 Testcontainers integration classes
data/samples/    clean / mismatch / malformed statement CSVs
demo/            end-to-end demo and fixture walkthrough scripts
docs/            design, security, operations, ADRs
.github/         CI and manual CD workflows
```

<details>
<summary>Console in dark mode</summary>

![LedgerFlow console overview in dark mode](docs/assets/console-overview-dark.png)

</details>

---

A user can create a simulated payment, capture it, get balanced ledger
postings, settle what a merchant is owed, import an external statement,
identify discrepancies, and resolve them with a complete audit trail —
and concurrent retries or failures cannot silently corrupt the
financial state.
