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
- **Reversal / correction**: a new entry with debits and credits swapped,
  referencing the original entry. The original is never edited.

## Core invariant
For every journal entry and currency: **Σ Debits = Σ Credits**.
Enforced three ways: `LedgerService` refuses to post an unbalanced entry,
the DB check constraints forbid negative/both-sided lines, and
`LedgerService.findUnbalancedEntryRefs()` can verify the whole ledger
with one query (used in integration tests).
