// Shared session login for the k6 scripts. Basic auth re-verifies the
// BCrypt password hash on EVERY request, which is CPU-bound: at 25
// concurrent VUs on a 1.5-CPU box a Basic-auth detail read measures
// a median of 2.3 s, while the same request on a session cookie
// measures 0.20 s (measured 2026-12-06, see docs/BENCHMARKS.md).
// Load tests must therefore use a session, or they measure auth cost,
// not the endpoint under test.
// Login itself is rate-limited (5 failures / 15 min), so only log in
// once per VU, with the correct demo credentials.
//
// k6 quirk (v0.55.0, verified 2026-12-06 against a local echo server
// as well as the app): a cookie stored in the VU's cookie jar is sent
// on exactly ONE subsequent request and then dropped from the jar, so
// relying on the jar makes every request after the first a 401.
// Workaround: capture the LF_SESSION token from the login response
// and send it as an explicit `Cookie` header on every request
// (verified: explicit header returns 200 on every iteration, while
// the jar returns 401 from the second iteration on).
import http from 'k6/http';
import { check } from 'k6';

const BASE = __ENV.BASE_URL || 'http://127.0.0.1:8080';

let token = null;
let csrfToken = null;
let currentUser = null;

const USERS = ['operator', 'auditor'];
const USER = __ENV.LOAD_USER || USERS[(__VU - 1) % USERS.length];

/** Log in as the requested user (default: the VU's assigned user). */
export function ensureSession(requestedUser) {
  const user = requestedUser || USER;
  if (token && currentUser === user) return token;
  const res = http.post(`${BASE}/api/v1/auth/login`,
    JSON.stringify({ emailOrUsername: user, password: user }),
    { headers: { 'Content-Type': 'application/json' } });
  check(res, { 'login 200': (r) => r.status === 200 });
  if (res.status === 200) {
    const sc = res.headers['Set-Cookie'] || '';
    token = sc.split(';')[0].split('=')[1] || null;
    // Session-authenticated state-changing requests need the CSRF
    // token issued at login (X-CSRF-Token header); Basic-auth
    // requests are exempt, which is why the Basic-auth version of
    // this script did not need it.
    csrfToken = res.json('csrfToken') || null;
    currentUser = user;
  }
  return token;
}

/** Headers carrying the session, for every authenticated request. */
export function sessionHeaders(user) {
  const t = ensureSession(user);
  return t ? { Cookie: 'LF_SESSION=' + t } : {};
}

/** Headers for session-authenticated writes (session + CSRF token). */
export function sessionWriteHeaders(user) {
  const h = sessionHeaders(user);
  if (csrfToken) h['X-CSRF-Token'] = csrfToken;
  return h;
}
