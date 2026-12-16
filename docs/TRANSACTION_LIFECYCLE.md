# LedgerFlow — Transaction Lifecycle

## Payment states

```
CREATED
   |  authorize()
   v
AUTHORIZED ---- void() ----> VOIDED
   |  capture()
   v
CAPTURED ---- refund(partial) ----> PARTIALLY_REFUNDED
   |                                   |  refund(rest)
   +---- refund(full) ----------------> REFUNDED

CREATED -- failed authorisation --> FAILED   (terminal)
```

## Transition rules
- `CREATED → AUTHORIZED` or `FAILED` (simulated processor decline).
- `AUTHORIZED → CAPTURED` or `VOIDED`. Authorisation posts **no**
  journal entry — money only moves at capture.
- `CAPTURED → PARTIALLY_REFUNDED → REFUNDED`. A refund may not exceed
  the refundable amount (`captured - refunded`); the DB check constraint
  enforces this too.
- `REFUNDED`, `VOIDED`, `FAILED` are terminal.
- **Refunds after settlement are rejected in v1** (409). The money has
  been paid out; a post-settlement refund needs a separate adjustment
  flow, listed in LIMITATIONS.md.

## Failed attempts
A failed authorisation/capture/refund is recorded as a `PaymentAttempt`
with status FAILED and a reason. The payment itself moves to FAILED only
for a failed authorisation; a failed capture leaves it AUTHORIZED so it
can be retried. A failed attempt is never presented as a success.

## Invalid transitions
Any transition not in the table above is rejected: the service throws
`IllegalStateException` (mapped to 409) and nothing is written. The
allowed-transition table lives in `PaymentStatus.allowedFrom()` and is
unit-tested.
