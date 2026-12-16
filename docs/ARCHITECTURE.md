# LedgerFlow — Architecture

## System overview

```
                +-------------------+
                |   REST clients    |  curl / demo.sh / (future UI)
                |  (HTTP Basic)     |
                +---------+---------+
                          | /api/v1
                +---------v---------+
                |  Spring Boot 3    |
                |  Controllers      |  DTOs + validation, @PreAuthorize
                +---------+---------+
                          |
        +-----------------+------------------+
        |                 |                  |
  PaymentService   LedgerService    SettlementService
  MerchantService  IdempotencySvc   ReconciliationService
  AuditService     StatementMatcher (pure logic)
        |                 |                  |
        +-----------------+------------------+
                          | JPA / JDBC
                +---------v---------+
                |  PostgreSQL 16    |
                |  Flyway V1..V3    |
                +-------------------+
```

## Layering rules
- Controllers are thin: they parse/validate input, call one service, map
  the result. They never touch entities or repositories directly.
- Services own transactions (`@Transactional`) and business rules. A
  business change and its ledger posting happen in the **same**
  transaction, so a posting failure rolls the business change back.
- Repositories are Spring Data JPA interfaces; custom queries live there,
  not in services.
- DTOs are the API contract. Entities are never accepted from clients
  (prevents mass-assignment of financial fields).

## Key design choices
- **Money as `long` paise** — ADR 0001.
- **Idempotency via stored responses + DB unique constraint** — ADR 0002.
- **Auto-match only unambiguous records** — ADR 0003.
- **Pessimistic write lock** on the payment row for capture/refund, plus
  `@Version` optimistic locking, so concurrent operations serialise and
  the loser fails cleanly with 409 instead of double-posting.
- **Flyway owns the schema** (`ddl-auto: validate`). Migrations are the
  source of truth for constraints; the application never auto-creates tables.

## Concurrency model
- One JVM, one Postgres. Correctness comes from the database: unique
  constraints (idempotency, settlement period, payment reference),
  check constraints (amounts, refund <= captured), row locks, and
  transactions — not from hoping a Java method is called once.
- Settlement creation is guarded by the unique (merchant, period) constraint
  and by selecting eligible payments in one transaction.

## Deployment
- `docker compose up -d` for PostgreSQL; `mvn spring-boot:run` for the app.
- Stateless API (HTTP Basic, no session) so the app can be scaled
  horizontally later; the database remains the single source of truth.

## Diagrams
(Generate from the code if presenting: the entity diagram is in
DOMAIN_MODEL.md; the sequence for capture/settlement/reconciliation is
in the respective design docs.)
