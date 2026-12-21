// Phase 3 load test: tenant-scoped payment list.
// Workload from docs/PERFORMANCE_ENGINEERING.md: the tenant-scoped
// payment list must not do an unbounded scan; the list is always
// merchant-scoped and page-size-clamped to 100 server-side.
import http from 'k6/http';
import { sleep } from 'k6';
import { sessionHeaders } from './session.js';
import { check } from 'k6';

export const options = {
  vus: parseInt(__ENV.VUS || '25', 10),
  duration: __ENV.DURATION || '2m',
  thresholds: {
    http_req_duration: ['p(95)<500'],
    http_req_failed: ['rate<0.01'],
  },
};

const BASE = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const MERCHANT_ID = __ENV.MERCHANT_ID;
if (!MERCHANT_ID) throw new Error('MERCHANT_ID env var is required');

export default function () {
  const page = (__VU + __ITER) % 5;
  const res = http.get(
    `${BASE}/api/v1/payments?merchantId=${MERCHANT_ID}&page=${page}&size=20`,
    { headers: sessionHeaders() },
  );
  check(res, {
    'status 200': (r) => r.status === 200,
    'page size <= 20': (r) => (r.json('content') || []).length <= 20,
  });
  sleep(1);
}
