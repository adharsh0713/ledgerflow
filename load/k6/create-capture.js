// Phase 3 load test: create + authorize + capture a payment.
// Workload from docs/PERFORMANCE_ENGINEERING.md: create/capture p95
// < 500 ms at 10 concurrent, with no duplicate posting (each request
// carries a unique idempotency key; the VU + iteration make it unique).
// Every payment is created under the load-test merchant
// (MERCHANT_ID env var) and labelled with merchant_reference
// "LOAD-<vu>-<iter>" so load-test records are identifiable and can be
// cleaned up or excluded from real figures.
import http from 'k6/http';
import { sleep } from 'k6';
import { sessionWriteHeaders } from './session.js';
import { check } from 'k6';

export const options = {
  vus: parseInt(__ENV.VUS || '10', 10),
  duration: __ENV.DURATION || '2m',
  thresholds: {
    http_req_duration: ['p(95)<500'],
    http_req_failed: ['rate<0.01'],
  },
};

const BASE = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const MERCHANT_ID = __ENV.MERCHANT_ID;
if (!MERCHANT_ID) throw new Error('MERCHANT_ID env var is required');

function post(path, body, key) {
  // Writes are OPERATOR-only: an auditor session gets a correct 403,
  // so the create/capture workload must always run as operator.
  return http.post(`${BASE}${path}`, JSON.stringify(body), {
    headers: { ...sessionWriteHeaders('operator'), 'Content-Type': 'application/json', 'Idempotency-Key': key },
  });
}

export default function () {
  // Idempotency keys must be unique PER RUN: k6 __ITER restarts at 0
  // every run, so reusing bare LOAD-<vu>-<iter> keys replays the
  // previous run's payments instead of creating new ones (found
  // 2026-12-06: a re-run showed 100% checks passing but created
  // almost no new payments — it was measuring replays). RUN_ID
  // defaults to the run start time; pass an explicit one to
  // reproduce a run's keys.
  const run = __ENV.RUN_ID || new Date().toISOString().replace(/[-:TZ.]/g, '').slice(0, 14);
  const tag = `LOAD-${run}-${__VU}-${__ITER}`;
  const create = post('/api/v1/payments', {
    merchantId: MERCHANT_ID,
    merchantReference: tag,
    amountPaise: 10000,
    currency: 'INR',
  }, `load-create-${tag}`);
  check(create, { 'create 201': (r) => r.status === 201 });
  if (create.status !== 201) { sleep(2); return; }
  const id = create.json('id');
  const authz = post(`/api/v1/payments/${id}/authorize`, {}, `load-auth-${tag}`);
  check(authz, { 'authorize 200': (r) => r.status === 200 });
  if (authz.status !== 200) { sleep(2); return; }
  const capture = post(`/api/v1/payments/${id}/capture`, {}, `load-cap-${tag}`);
  check(capture, {
    'capture 200': (r) => r.status === 200,
    'captured': (r) => r.json('status') === 'CAPTURED',
  });
  sleep(2);
}
