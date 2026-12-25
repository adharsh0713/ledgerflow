# LedgerFlow — Benchmarks

## Status
Measured 2026-12-06 (Phase 3). Every number below was measured; the
doc's targets are quoted next to the measurement they are compared
with, never as results. Where a target was missed, the miss is stated.

## Environment (all local measurements)
- App: Spring Boot 3.3.5, Java 17.0.21.1 (Temurin), Maven 3.9.9,
  `mvn spring-boot:run`, Hikari pool 10, `connection-timeout` 5000 ms,
  `minimum-idle` 2, Hibernate JDBC `batch_size` 50.
- DB: PostgreSQL 16.15 (Ubuntu `postgresql 16+257build1.1`), localhost,
  databases `ledgerflow` (app) and `ledgerflow_bench` (EXPLAIN).
  JVM run with `-Djava.net.preferIPv4Stack=true` (the development environment
  intercepts IPv4-mapped IPv6 DB connections; see the progress log).
- Machine: development VM, 1.5 shared CPUs, 6 GB RAM. Latencies here are
  development-environment numbers, not production numbers.
- Dataset: scratch seed `bench/seed-bench-data.sql` (NOT the Phase 4
  generator), deterministic seed 0.42, skew ~90% of rows in one
  merchant: 10,000 payments (9,000 default tenant, merchant
  `BENCH-BIG` `11111111-1111-1111-1111-111111111111`; 500 each in two
  small tenants), mixed statuses (70% CAPTURED, 10%
  PARTIALLY_REFUNDED, 10% AUTHORIZED, 5% REFUNDED, 5% CREATED),
  8,552 journal entries, 25,654 journal lines, 1 settlement batch
  `STL-BENCH-001` (500 items). Statement files
  `bench/stmt-10k-run{1,2,3}.csv` (10,001 lines: header + 10,000
  rows; 6,200 refs — 85% exact, 10% amount −1, 5% date +5d — plus
  3,800 unmatched-external; 1,000 payments left unmatched-internal).
- Warm-up: the app was started once and health-checked before each
  series; the first run of a series is usually the slowest (JIT,
  plan cache) and is reported, not hidden. Each series ran 3 times;
  the median is the headline number.
- Live deployment (`https://ledgerflow.antideploy.app`, Neon free
  tier) still runs pre-Phase-3 code at the time of writing; live
  numbers below are a BASELINE of that code, reported warm and cold
  separately, never blended.

## 1. Reconciliation import, 10k rows — before vs after (the centrepiece)

| | Before (commit `1c3e215`) | After (Phase 3) |
| --- | --- | --- |
| Run 1 | 469.3 s | 5.39 s |
| Run 2 | 529.0 s | 3.80 s |
| Run 3 | interrupted (see note) | 2.08 s |
| **Median** | **~499 s (2 runs)** | **3.80 s** |
| Counts | matched 5,270, exceptions 5,730 | matched 5,270, exceptions stored 1,000 + suppressed 4,730 (= 5,730) |
| Status | `IMPORTED` | `COMPLETED`, `processedRows` 10,000 |

~130x faster. The counts are identical (the 1,000-exception cap
only changes how many exception rows are *stored*; the total is
preserved as stored + suppressed).

**Before — root cause (measured, not guessed).** A jstack dump during
a baseline import showed the Tomcat thread burning 379 s CPU in
`IdentityHashMap.resize` inside Hibernate cascade
(`Cascade.cascadeCollectionElements` → persist): the old code added
every staged line to `importRecord.getLines()` with
`CascadeType.ALL`, so every flush cascaded over all staged rows
(quadratic). No active DB query was running; the JVM sat at 100%
CPU. The rewrite removes the cascade (lines are never added to the
import record) and stages in batches of 500, each in its own
transaction.

**After — phase breakdown** (`IMPORT_METRICS` log lines, run 2, the
median): parse 42 ms, stage 3,161 ms, match 13 ms, peak heap
136 MB, total 3,627 ms. Stage (batch inserts + flush) dominates;
parse and match are negligible. Run 1 was slower (stage 4,393 ms)
and run 3 faster (stage 1,488 ms) — warm-up, reported as-is.

**Baseline run 3 note.** The baseline loop was killed by the environment
(SIGTERM) during run 3 when the VM was replaced mid-task, so the
baseline median is over 2 runs (469.3 / 529.0 s). The after numbers
were measured after the VM was rebuilt (same code, same dataset,
same seed — the re-seed was verified identical: aggregate balance
399,596,299 in both).

**Targets.** Spec: 100k-row parse/stage < 60 s, reconciliation
< 120 s — see §2. The 10k import is far inside both.

## 2. Reconciliation import, 100k rows

Measured 2026-12-06, local app, 100k-row files
(`bench/stmt-100k-run{1,2}.csv`, 5.9 MB, 100,001 lines: 62,000 refs
— 85% exact, 10% amount −1, 5% date +5d — plus 38,000
unmatched-external; 10,000 payments left unmatched-internal),
against the 100k seeded dataset (90,000 default-tenant payments,
85,502 journal entries, 256,504 lines).

| | Run 1 | Run 2 |
| --- | --- | --- |
| Total | 30.24 s | 18.62 s |
| Parse | 383 ms | 554 ms |
| Stage (batch inserts) | 25,852 ms | 15,088 ms |
| Match | 87 ms | 6 ms |
| Peak heap | 413 MB | 322 MB |
| Matched | 52,700 | 52,700 |
| Exceptions stored / suppressed | 1,000 / 56,300 | 1,000 / 56,300 |
| Status / processedRows | COMPLETED / 100,000 | COMPLETED / 100,000 |

**Spec targets: parse/stage < 60 s — met (30.2 / 18.6 s);
reconciliation < 120 s — met.** The exception total (57,300 =
6,200 amount + 3,100 date + 38,000 external + 10,000
unmatched-internal) matches the file's construction exactly.

**The 10,000-row entitlement blocked this run at first.** The
default tenant's plan limit is `max_import_rows = 10,000`
(`TenantEntitlement`, V4 seed), so the 100k file was rejected with
400 "Statement exceeds the tenant import limit of 10000 rows". The
benchmark raised the default tenant's entitlement to 200,000 in
the benchmark DB only (data change, not a code change); the limit
itself is still enforced. Consequence: the spec's 100k target is
only reachable for tenants whose plan allows it — the default plan
does not. That is a product decision for the maintainer, not a
performance result.

**Bounded-memory caveat.** Parse is streaming (one line at a time,
no whole-file String) but the validated rows are still accumulated
in a `List<ParsedRow>` for the batch phase, so peak heap reached
413 MB at 100k rows. Bounded, but not minimal: a fully streaming
pipeline would stage each batch during the parse instead of
holding all rows. Noted as a future optimisation, not fixed here.

## 3. Merchant ledger — correctness fix, not just speed

| | Before | After |
| --- | --- | --- |
| Balance for `BENCH-BIG` | 23,609,925 paise (Rs 236,099.25) — **wrong** | **399,596,299 paise** (verified equal to the SQL aggregate) |
| Entries returned | 952 (all loaded) | 100 per page, `totalEntries` 8,552 |
| Payload | 643,600 bytes | 67,782 bytes |
| Time (3 runs) | 0.345 / 0.305 / 0.324 s (median 0.324 s) | 1.045 / 0.374 / 0.346 s (median 0.374 s) |

The old code summed the first 1,000 payments' loaded entries and
lines in Java, so the balance was truncated; the new code takes the
balance from one SQL aggregate and pages the entries. Wall time is
unchanged (the first after-run includes plan warm-up); the win is
correctness, bounded memory, and a 10x smaller payload. At 100k
rows the aggregate query itself takes 935 ms (EXPLAIN ANALYZE,
§5) — sub-second, and the endpoint stays bounded.

## 4. Single-request latencies (local, warm, new code)

| Endpoint | Run 1 | Run 2 | Run 3 | Median |
| --- | --- | --- | --- | --- |
| `GET /api/v1/payments/{id}` (Basic auth) | 163 ms | 154 ms | 153 ms | 154 ms |
| `GET /api/v1/payments/{id}` (session cookie) | 48 ms | — | — | 48 ms |
| `GET /api/v1/payments?merchantId=..&size=20` | 298 ms | 184 ms | 159 ms | 184 ms |
| `GET /api/v1/payments/timeline?merchantId=..&size=5` | 190 ms | — | — | 190 ms |
| Page-size clamp (`size=10000`) | returns 100 rows | — | — | — |

**Basic auth vs session (measured).** 25 concurrent Basic-auth
detail reads: median 2.32 s, max 2.62 s. The same 25 requests on a
session cookie: median 0.20 s, max 0.30 s. Basic auth re-verifies
the BCrypt hash on every request (CPU-bound on 1.5 shared CPUs);
the query itself is ~50 ms. Clients that poll must log in once and
reuse the session. The k6 scripts do this (`load/k6/session.js`).

## 5. k6 load tests (local, warm, new code)

Tool: k6 v0.55.0 (`~/workspace/tools/k6/k6`). Scripts in `load/k6/`.
Auth: session cookie per VU (explicit `Cookie` header — see the k6
quirk note below), users rotated operator/auditor where the endpoint
allows; create/capture uses operator only. Each script logs in once
per VU; the login requests (~460 ms BCrypt each, 25 of them) are
included in the duration distribution and inflate p95 slightly —
the median and p90 are the clean endpoint figures.

| Workload | VUs | Duration | Requests | Throughput | p50 | p90 | p95 | Failed | Target |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Read payment detail | 25 | 1 min | 8,849 | 147/s | 176 ms | 217 ms | **278 ms** | 0.00% | p95 < 250 ms at 25 concurrent — **missed by 28 ms** |
| Tenant-scoped payment list (paced ~1 req/s/VU) | 25 | 1 min | 1,382 | 22.7/s | 17 ms | 29 ms | 412 ms* | 0.00% | — |
| Create + authorize + capture (paced ~1 payment/2 s/VU) | 10 | 1 min | 770 | 12.5/s | 17 ms | 101 ms | **231 ms** | 1.29%† | p95 < 500 ms at 10 concurrent — **met** |

\* List p95 is inflated by the 25 one-off login requests (~460 ms
each); the endpoint p90 is 29 ms.
† The 10 failed requests were 10 login attempts at run start that
hit Hikari pool timeouts (10/10 connections busy, see §6); each VU
retried login on its next iteration and succeeded — all 250
`LOAD-*` payments created in that run ended CAPTURED. No duplicate
posting: every payment was created with a unique idempotency key.

**Read-detail p95 miss.** 278 ms vs the 250 ms local goal at 25
concurrent VUs. The median request is 176 ms; the tail is the
session filter's per-request `lastSeenAt` UPDATE plus BCrypt-free
session lookup under 147 req/s on 1.5 shared CPUs. Not a query
problem (single-request detail is 48 ms). Recorded as a miss, not
explained away.

**Why the list/create runs are paced.** The Phase 3 rate limiter
(1,200/min lists, 600/min writes per actor) makes a single-actor
back-to-back 25-VU run limiter-bound: an unpaced 25-VU list run
returned 98.69% 429s, and an unpaced create run 99.93% 429s — the
limiter, not the database, was the bottleneck. The paced runs above
measure the endpoint; the limiter itself is unit-tested
(`ApiRateLimiterTest`) and the unpaced runs are recorded here as
evidence that it bites. A single actor issuing back-to-back
requests at 25-VU volume is limiter-bound by design.

**k6 cookie-jar quirk (v0.55.0, verified).** A cookie stored in the
VU's jar is sent on exactly one subsequent request and then dropped
from the jar — verified against a local echo server as well as the
app, so it is a k6 behaviour, not an app bug. The scripts therefore
capture the `LF_SESSION` token from the login response and send it
as an explicit `Cookie` header on every request (verified: explicit
header returns 200 on every iteration; the jar returns 401 from the
second iteration on). Session-authenticated writes also need the
`X-CSRF-Token` from the login response; the create script sends it.

## 6. Pool exhaustion as a controlled 503 (live-verified)

- Unit tests: pool-exhaustion cause chain → 503 `POOL_EXHAUSTED`;
  non-pool transaction failure stays 500 (both green).
- Live verification 2026-12-06: app restarted with a 2-connection
  pool, 200 concurrent ledger requests → **149×200, 35×503** with
  body `{"status":503,"error":"Service Unavailable","message":
  "Service temporarily unavailable: the database connection pool is
  exhausted; retry shortly","code":"POOL_EXHAUSTED",...}`, and
  16×401 (see below). With the normal 10-connection pool, 40
  concurrent detail requests all returned 200.
- The 16×401s are a known gap (see LIMITATIONS.md): requests that
  fail inside `SessionAuthenticationFilter` (session lookup) fall
  through to a 401 with an empty body, because the filter swallows
  the exception; only failures past the filter reach the 503
  handler. All 16 shared one session cookie under 200-way
  concurrency. **Fixed**: the
  session, API-credential and CSRF filters now write the same 503
  `POOL_EXHAUSTED` from the filter itself — this paragraph is the
  historical Phase 3 measurement, not the current behaviour.
- Do not set the pool to 1: Flyway and the EntityManagerFactory
  contend for the single connection at startup and the app fails to
  boot (measured).

## 7. EXPLAIN ANALYZE (PostgreSQL 16.15, seeded data)

Full output: `bench/baseline-explain.txt` (10k, before),
`bench/after-v7-explain.txt` (10k, V7 indexes live),
`bench/explain-100k.txt` (100k). The V7 indexes did **not** change
any 10k-row plan — at 10k rows the big merchant holds ~70% of the
tenant's rows, so the filters are not selective and the planner
seq-scans (correctly). The indexes are justified by the
tenant-leading rule and by the 100k plans, not by a 10k plan change.

| Query | 10k before | 10k after V7 | 100k |
| --- | --- | --- | --- |
| Q1 payment list (merchant+status) | 6.6 ms seq | 5.6 ms seq | **49.6 ms, Bitmap Index Scan** on `idx_payments_tenant_merchant_status` |
| Q2 tenant-only list | 6.8 ms seq | 5.6 ms seq | 55.0 ms seq |
| Q3 findByStatus | 4.5 ms seq | 4.6 ms seq | 44.9 ms seq |
| Q4 old ledger IN path | 24.4 ms | 20.9 ms | 116.6 ms |
| Q5 aggregate balance (IN formulation) | 95.5 ms | 90.9 ms | 843.9 ms |
| Q5b aggregate balance (EXISTS, the production query) | 66.8 ms | — | **935.3 ms** |
| Q6 unmatched-internal, whole tenant | 5.1 ms seq | 5.2 ms seq | 47.8 ms seq |
| Q7 unmatched-internal, date-scoped | 5.3–6.2 ms seq | — | 42.0 ms parallel seq |
| Q8 candidate lookup by reference | 0.04 ms idx | — | 0.077 ms idx |
| Q9 statement lines by payment_ref | 0.02 ms | — | 0.014 ms |
| Q10 exceptions by tenant+status | 0.03 ms idx | — | 0.027 ms idx |

Notes: Q7's date scope barely helps on this seed because the seed
spans only 3 days, so the window covers most rows — the benefit
depends on the statement's date range vs the payment history span.
Q5b at 100k does 85,501 per-row index lookups (nested loop over
journal entries); 935 ms is sub-second and bounded, and is the
price of a correct aggregate with no materialised balance. The
planner's row estimates on the seeded data are poor (Q1 estimated
31 rows, actual 6,550) — `ANALYZE` after seeding would help; the
numbers above are the measured plans as-is.

## 8. Live deployment (Neon free tier, pre-Phase-3 code — baseline)

Measured 2026-12-06 ~19:16–19:19 IST, k6 v0.55.0, 1-minute runs,
session auth, against `https://ledgerflow.antideploy.app` (still
pre-Phase-3 code — this is the BASELINE for the maintainer's
post-deploy comparison, not a Phase 3 result).

- Cold start: the first request after idle (`GET /actuator/health`)
  timed out at 30 s (Neon waking). The next request answered in
  1.6 s. Warm and cold are reported separately, never blended.
- Read payment detail, 25 VUs, 1 min: 2,027 requests, 0 failures,
  p50 663 ms, p90 847 ms, **p95 999 ms**, 33.5 req/s. (Local p95 was
  278 ms — the difference is Neon round-trip + TLS + the old code.)
- Tenant-scoped payment list, 25 VUs paced, 1 min: 998 requests,
  0 failures, p50 438 ms, **p95 708 ms**, 16.3 req/s.
- Create + authorize + capture, 10 VUs paced, 1 min, dedicated
  merchant `LOAD-TEST-1206` (`5ffd5184-03f9-4bf2-b115-d69376c85253`),
  refs `LOAD-<vu>-<iter>`: 517 requests, 0 failures, p50 484 ms,
  **p95 795 ms**, ~169 payments created and captured. Those
  load-test records remain in the live DB, labelled, under the
  dedicated merchant.
- The live list/create runs did NOT hit the (old-code) rate limits
  because the old code has none on those endpoints; the new limits
  apply after the Phase 3 deploy.

## 9. Live deployment, post-Phase-3 deploy (2026-12-06 ~19:29–19:36 IST)

Measured after deploy `85d96e04`, k6 v0.55.0,
60-second runs, session auth, warm deployment (health answered in
~0.5 s before the runs; cold first request is reported separately
and never blended in). Compare against §8 (pre-Phase-3 baseline).

- Read payment detail, 25 VUs, 1 min: 2,222 requests, 0 failures,
  checks 100% (4,419/4,419), p50 627 ms, p90 724 ms, **p95 817 ms**,
  36.7 req/s. Baseline p95 was 999 ms: −18%. Still above the doc's
  250 ms local goal — the live floor is Neon round-trip + TLS
  (minimum observed 428 ms), so the local goal is not a live SLA.
- Tenant-scoped payment list, 25 VUs, 1 min: 963 requests,
  0 failures, checks 100% (1,901/1,901), p50 509 ms, p90 624 ms,
  **p95 768 ms**, 15.7 req/s. Baseline p95 was 708 ms: +8%, within
  Neon free-tier variance, not an improvement — recorded as such.
- Create + authorize + capture, 10 VUs, 1 min, dedicated merchant
  `LOAD-TEST-1206`, fresh `RUN_ID=P3POST2` keys: 538 requests,
  0 failures, checks 100% (714/714), p50 457 ms, p90 554 ms,
  **p95 625 ms**, 8.5 req/s; 176 new payments created and captured
  (LOAD-TEST merchant total 183 → 359). Baseline p95 was 795 ms:
  −21%. Still above the 500 ms local goal (live floor: minimum
  observed 371 ms).
- **Two invalidated runs, recorded so nobody reuses them:** the
  first post-deploy create run (p95 625 ms) and its re-run
  (p95 534 ms, 100% checks) were replay-contaminated. The script
  alternated operator/auditor per VU, so auditor creates correctly
  403'd (25% of checks failed in run 1 — a script bug, fixed by
  forcing `operator` in `sessionWriteHeaders('operator')`), and
  the bare `LOAD-<vu>-<iter>` keys repeated the baseline run's
  keys, so most "201 creates" were idempotency replays, not fresh
  payments (LOAD-TEST total barely moved: 179 → 183). Fixed in
  `load/k6/session.js` + `create-capture.js`: run-unique `RUN_ID`
  prefix in every tag/key. The numbers above are from the fixed
  script only.

## 10. Coverage

JaCoCo 0.8.11, measured after the full unit run (99 tests):
**line 22.8% (642/2,814), instruction 23.6%, branch 20.0%,
method 26.3%, class 40.0%.** See `docs/TEST_PLAN.md`. The figure
is low because the service/controller code is exercised mainly by
the Testcontainers integration tests, which cannot run in the
development environment (no Docker). Do not quote a higher number.
