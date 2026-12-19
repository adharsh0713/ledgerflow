# LedgerFlow — Accounting Policy

## Currency and units
- Single currency: **INR**. All amounts are integer **paise** (`long`,
  1 INR = 100 paise). No floating point anywhere (ADR 0001).

## Chart of accounts
| Code | Account | Type |
| --- | --- | --- |
| 1000 | Processor Receivable | Asset |
| 2000 | Merchant Payable | Liability |
| 3000 | Fee Revenue | Revenue |
| 4000 | Settlement Clearing | Liability |

## Fee policy
- **2% of the captured amount**, rounded half-up to the nearest paise.
- Fee is charged once, at capture, on the captured amount.
- On a refund, the fee is refunded proportionally: 2% of the refunded
  amount, rounded half-up. (Documented policy choice; a real processor
  might keep the fee — that would be a different, equally valid policy,
  but it must be stated, not assumed.)

## Split-refund rounding (defined policy, Phase 2)

The fee reversal is computed **per refund call** at 2% half-up on that
call's refund amount — never on the cumulative refunded total. This
diverges from fee-on-total, and the divergence is the defined policy,
not a bug: each refund is priced on its own.

Worked divergence: two refunds of 25 paise each reverse 1 paise of fee
each (2 paise total), while `feeFor(50)` = 1 paise. A merchant refunded
in two 25-paise calls therefore gets 1 paise more fee back than a
merchant refunded once for 50 paise. The ledger stays balanced either
way (the reversal entry is built from the per-call figure), and
`Money.feeRefundFor` is the single implementation of the rule.
`MoneyTest.splitRefundFeeReversalIsPerCallNotOnTotal` asserts it.

## Worked example — ₹100 payment, ₹2 fee

Capture of ₹100.00 (10,000 paise), fee ₹2.00 (200 paise):

| Account | Debit | Credit |
| --- | --- | --- |
| Processor Receivable (1000) | ₹100.00 | — |
| Merchant Payable (2000) | — | ₹98.00 |
| Fee Revenue (3000) | — | ₹2.00 |
| **Total** | **₹100.00** | **₹100.00** |

## Other postings
- **Partial refund of ₹50** (fee refund ₹1):
  Dr Merchant Payable ₹49 / Dr Fee Revenue ₹1 / Cr Processor Receivable ₹50.
- **Settlement of net ₹98**: Dr Merchant Payable ₹98 / Cr Settlement
  Clearing ₹98. (The actual payout from Settlement Clearing to a bank
  account is out of scope for v1; the clearing balance is the amount
  owed out.)
- **Payout of net ₹98** (simulated, Phase 2): Dr Settlement Clearing
  ₹98 / Cr Processor Receivable ₹98 — the processor pays the settled
  amount out of what it collected. Posted in the same transaction as
  the SUCCEEDED payout attempt, exactly once per batch.
- **Reversal / correction**: a new entry with debits and credits swapped,
  referencing the original entry. The original is never edited.

## Settlement cutoff (Asia/Kolkata, Phase 2)

Settlement periods are interpreted in **Asia/Kolkata**, not UTC and
not server-local time. The default cutoff is period-end 23:59:59
Asia/Kolkata (18:29:59 UTC), resolved to a UTC instant and stored on
the batch together with the originating timezone and policy
(`cutoffTimezone`, `cutoffPolicy`). An explicitly supplied cutoff
instant is honoured as-is and recorded as `EXPLICIT_INSTANT`.
Batches created before Phase 2 were cut off at period-end 23:59:59
UTC; they keep `cutoffTimezone: UTC` and
`cutoffPolicy: LEGACY_UTC_PERIOD_END` — the history is not rewritten.
`SettlementCutoff` is the single implementation of the rule, and
`SettlementCutoffTest` asserts the 2026-12-03 boundary instant.

## Core invariant
For every journal entry and currency: **Σ Debits = Σ Credits**.
Enforced three ways: `LedgerService` refuses to post an unbalanced entry,
the DB check constraints forbid negative/both-sided lines, and
`LedgerService.findUnbalancedEntryRefs()` can verify the whole ledger
with one query (used in integration tests).
