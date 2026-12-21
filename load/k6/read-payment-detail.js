// Phase 3 load test: read payment detail.
// Workload from docs/PERFORMANCE_ENGINEERING.md: read payment detail
// p95 < 250 ms at 25 concurrent (local benchmark goal, not an SLA).
//
// Usage (local app):
//   BASE_URL=http://127.0.0.1:8080 PAYMENT_ID=<id> \
//     ~/workspace/tools/k6/k6 run load/k6/read-payment-detail.js
// Usage (live, warm, labelled load-test merchant):
//   BASE_URL=https://ledgerflow.antideploy.app PAYMENT_ID=<id> \
//     ~/workspace/tools/k6/k6 run load/k6/read-payment-detail.js
// Auth: session cookie — each VU logs in once (see session.js).
// Basic auth is deliberately NOT used: it re-verifies BCrypt per
// request and would measure auth cost, not the endpoint. The payment
// id must belong to the load-test merchant; see load/k6/README.md.
import http from 'k6/http';
import { sessionHeaders } from './session.js';
import { check } from 'k6';

export const options = {
  vus: parseInt(__ENV.VUS || '25', 10),
  duration: __ENV.DURATION || '2m',
  thresholds: {
    http_req_duration: ['p(95)<250'],
    http_req_failed: ['rate<0.01'],
  },
};

const BASE = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const PAYMENT_ID = __ENV.PAYMENT_ID;
if (!PAYMENT_ID) throw new Error('PAYMENT_ID env var is required');

export default function () {
  const res = http.get(`${BASE}/api/v1/payments/${PAYMENT_ID}`, { headers: sessionHeaders() });
  check(res, {
    'status 200': (r) => r.status === 200,
    'has id': (r) => r.json('id') === PAYMENT_ID,
  });
}
