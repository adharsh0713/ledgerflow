#!/usr/bin/env python3
"""Phase 3 fallback load tool (stdlib only).

Equivalent of the k6 scripts in load/k6/ for environments where k6 is
not installed. Uses urllib + a thread pool; reports p50/p95, throughput
and error rate. Not a replacement for k6 when k6 is available — prefer
the k6 scripts; this exists so a load number can still be measured
without it.

Usage:
  python3 bench/load.py --base http://127.0.0.1:8080 --mode read \
      --payment-id <id> --vus 25 --seconds 120
  python3 bench/load.py --base http://127.0.0.1:8080 --mode list \
      --merchant-id <id> --vus 25 --seconds 120
  python3 bench/load.py --base http://127.0.0.1:8080 --mode create \
      --merchant-id <id> --vus 10 --seconds 120
Auth: HTTP Basic from LF_AUTH=user:password (a real account in the
target tenant; the seeded demo logins were removed in V10, and a demo
sandbox is capped at 200 payments so it cannot drive a load test).
"""
import argparse
import os
import base64
import json
import statistics
import sys
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

_lf_auth = os.environ.get("LF_AUTH")
if not _lf_auth:
    sys.exit("Set LF_AUTH=user:password for a real account in the target tenant "
             "(demo logins were removed in V10)")
AUTH = "Basic " + base64.b64encode(_lf_auth.encode()).decode()


def req(base, method, path, body=None, key=None):
    data = json.dumps(body).encode() if body is not None else None
    r = urllib.request.Request(base + path, data=data, method=method)
    r.add_header("Authorization", AUTH)
    if data is not None:
        r.add_header("Content-Type", "application/json")
    if key:
        r.add_header("Idempotency-Key", key)
    t0 = time.monotonic()
    try:
        with urllib.request.urlopen(r, timeout=30) as resp:
            payload = resp.read()
            return (time.monotonic() - t0) * 1000, resp.status, payload
    except urllib.error.HTTPError as e:
        return (time.monotonic() - t0) * 1000, e.code, b""
    except Exception:
        return (time.monotonic() - t0) * 1000, 0, b""


def worker(base, mode, args, stop, results, counter):
    n = 0
    while not stop.is_set():
        n += 1
        tag = f"LOADPY-{threading.get_ident()}-{n}"
        if mode == "read":
            ms, status, _ = req(base, "GET", f"/api/v1/payments/{args.payment_id}")
            ok = status == 200
        elif mode == "list":
            ms, status, _ = req(base, "GET",
                                f"/api/v1/payments?merchantId={args.merchant_id}&page=0&size=20")
            ok = status == 200
        else:  # create: create + authorize + capture, one timed op each
            ms, status, payload = req(base, "POST", "/api/v1/payments",
                                      {"merchantId": args.merchant_id,
                                       "merchantReference": tag,
                                       "amountPaise": 10000, "currency": "INR"},
                                      key=f"loadpy-create-{tag}")
            ok = status == 201
            if ok:
                pid = json.loads(payload)["id"]
                _, s2, _ = req(base, "POST", f"/api/v1/payments/{pid}/authorize", {},
                               key=f"loadpy-auth-{tag}")
                _, s3, p3 = req(base, "POST", f"/api/v1/payments/{pid}/capture", {},
                                key=f"loadpy-cap-{tag}")
                ok = s2 == 200 and s3 == 200 and json.loads(p3)["status"] == "CAPTURED"
        results.append((ms, ok))
        counter[0] += 1


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--mode", choices=["read", "list", "create"], required=True)
    ap.add_argument("--payment-id")
    ap.add_argument("--merchant-id")
    ap.add_argument("--vus", type=int, default=25)
    ap.add_argument("--seconds", type=int, default=120)
    args = ap.parse_args()
    if args.mode == "read" and not args.payment_id:
        ap.error("--payment-id is required for read mode")
    if args.mode in ("list", "create") and not args.merchant_id:
        ap.error("--merchant-id is required for list/create mode")

    results, counter, stop = [], [0], threading.Event()
    with ThreadPoolExecutor(max_workers=args.vus) as pool:
        futs = [pool.submit(worker, args.base, args.mode, args, stop, results, counter)
                for _ in range(args.vus)]
        time.sleep(args.seconds)
        stop.set()
        for f in futs:
            f.result()

    lat = sorted(ms for ms, _ in results)
    ok = sum(1 for _, good in results if good)
    print(f"mode={args.mode} vus={args.vus} duration={args.seconds}s "
          f"requests={len(lat)} ok={ok} errors={len(lat) - ok}")
    if lat:
        print(f"latency_ms p50={statistics.median(lat):.1f} "
              f"p95={lat[int(0.95 * len(lat)) - 1]:.1f} "
              f"p99={lat[int(0.99 * len(lat)) - 1]:.1f} max={lat[-1]:.1f}")
        print(f"throughput={len(lat) / args.seconds:.1f} req/s")


if __name__ == "__main__":
    sys.exit(main())
