# LedgerFlow — API Reference

Base: `http://localhost:8080/api/v1`. Auth: HTTP Basic.
Demo users: `operator/operator` (OPERATOR), `auditor/auditor` (AUDITOR),
`merchant/merchant` (MERCHANT_VIEWER). All errors share one shape:
`{timestamp, status, error, message, path}`.

## Merchants
```bash
POST /api/v1/merchants            # OPERATOR
{"merchantCode":"ACME-RETAIL","name":"Acme Retail","email":"ops@acme.example"}
# -> 201 {id, merchantCode, name, email, status, createdAt}

GET /api/v1/merchants/{id}        # any role
GET /api/v1/merchants/{id}/ledger # any role -> {merchantId, merchantPayableBalancePaise,
                                  #   merchantPayableBalance, entries:[...]}
```

## Payments
```bash
POST /api/v1/payments             # OPERATOR, Idempotency-Key header supported
{"merchantId":"<uuid>","merchantReference":"PAY-001","amountPaise":10000}
# -> 201 {id, merchantId, merchantReference, amountPaise, currency:"INR",
#         status:"CREATED", capturedPaise:0, refundedPaise:0, feePaise:0,
#         refundablePaise:0, netPayablePaise:0, ...}

POST /api/v1/payments/{id}/authorize   # OPERATOR  {} -> status AUTHORIZED
POST /api/v1/payments/{id}/capture     # OPERATOR  {} or {"amountPaise":10000}
POST /api/v1/payments/{id}/refund      # OPERATOR  {"amountPaise":5000}
POST /api/v1/payments/{id}/void        # OPERATOR  (AUTHORIZED only)
GET  /api/v1/payments/{id}             # any role
GET  /api/v1/payments?merchantId=..&status=CAPTURED&page=0&size=20
```
`{"simulateFailure":true}` on authorize/capture/refund makes the simulated
processor fail that attempt (payment stays in its previous state, except a
failed authorisation moves it to FAILED).

## Settlements
```bash
POST /api/v1/settlements          # OPERATOR, Idempotency-Key supported
{"merchantId":"<uuid>","periodStart":"2026-12-01","periodEnd":"2026-12-03"}
# -> 201 {id, batchRef, merchantId, periodStart, periodEnd, status:"COMPLETED",
#         grossAmountPaise, feeAmountPaise, refundAmountPaise, netPayablePaise,
#         itemCount, items:[{paymentId, merchantReference, gross, fee, refund, net}]}

GET /api/v1/settlements/{id}      # any role
```

## Reconciliation
```bash
POST /api/v1/reconciliation/imports   # OPERATOR, multipart form, field "file"
# -> 201 {id, fileName, fileHash, status, totalRows, matchedCount,
#         exceptionCount, replayed:false, createdAt}
# Re-importing the same file -> 200, replayed:true, same id.

GET /api/v1/reconciliation/imports/{id}              # any role
GET /api/v1/reconciliation/exceptions?status=OPEN&page=0&size=20
POST /api/v1/reconciliation/exceptions/{id}/resolve  # OPERATOR, AUDITOR
{"resolutionNotes":"...","assignedTo":"operator"}    # -> status RESOLVED
```

## Status codes
201 created, 200 ok, 400 validation / no eligible payments / malformed
statement, 401 unauthenticated, 403 wrong role, 404 not found,
409 conflict (invalid transition, duplicate idempotency key with a
different body, duplicate settlement, refund after settlement),
422 simulated processor failure.
