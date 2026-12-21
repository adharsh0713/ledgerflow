# Phase 3 load tests (k6)

Scripts for the workloads in `docs/PERFORMANCE_ENGINEERING.md`. The
concurrency levels in the scripts are the doc's starting points, not
SLAs: read payment detail 25 VUs, create/capture 10 VUs, payment list
25 VUs. k6 thresholds in each script encode the doc's local goals
(read p95 < 250 ms, create/capture p95 < 500 ms); a threshold breach
fails the run and is reported as a miss, not silently ignored.

## Tool

k6 v0.55.0, binary at `~/workspace/tools/k6/k6` (downloaded from
GitHub releases 2026-12-06; the development environment had no k6 installed and apt
had no k6 package). It is deliberately NOT committed to the repo.

## Auth: session cookies, not Basic auth

Every script logs in once per VU (`session.js`) and reuses the
session cookie. Basic auth re-verifies the BCrypt password hash on
every request: measured 2026-12-06, 25 concurrent Basic-auth detail
reads had a median of 2.3 s, while the same requests on a session
cookie had a median of 0.20 s on the same box. A Basic-auth load run
measures auth cost, not the endpoint under test.

## Running against the local app

```bash
cd ~/workspace/projects/ledgerflow
# start the app first (see docs/OPERATIONS.md), then:
BASE_URL=http://127.0.0.1:8080 PAYMENT_ID=<id> \
  ~/workspace/tools/k6/k6 run load/k6/read-payment-detail.js
BASE_URL=http://127.0.0.1:8080 MERCHANT_ID=<id> \
  ~/workspace/tools/k6/k6 run load/k6/payment-list.js
BASE_URL=http://127.0.0.1:8080 MERCHANT_ID=<id> \
  ~/workspace/tools/k6/k6 run load/k6/create-capture.js
```

`PAYMENT_ID` / `MERCHANT_ID` come from the seeded benchmark data
(`bench/seed-bench-data.sql`: merchant `BENCH-BIG`,
`11111111-1111-1111-1111-111111111111`; any payment id of that
merchant works for the read test).

## Running against live

Live is `https://ledgerflow.antideploy.app` (Neon free tier, cold
starts after idle). Rules:

- Warm the deployment first (a few plain requests) and report
  cold-start-affected runs separately — never blend warm and cold
  into one p95.
- Use a dedicated load-test merchant/tenant and idempotency keys;
  `create-capture.js` labels every payment `LOAD-<run>-<vu>-<iter>`
  so load-test records are identifiable and excludable. The run
  prefix matters: k6 `__ITER` restarts at 0 every run, so bare
  `LOAD-<vu>-<iter>` keys replay the previous run instead of
  creating new payments. Pass `RUN_ID` explicitly to reproduce a
  run's keys, or let it default to the run start time.
- `create-capture.js` always runs as `operator`: writes are
  OPERATOR-only, so an auditor session correctly gets 403 on create.
  (An earlier version alternated operator/auditor per VU and 25% of
  its checks failed with 403s — a script bug, not an app failure.)
- Keep volumes modest (the 2-minute defaults); do not run the
  create/capture script against live with more than 10 VUs without
  the maintainer's say-so — it creates real ledger postings.

## Results

Measured numbers live in `docs/BENCHMARKS.md`. Never present the
doc's targets as results.
