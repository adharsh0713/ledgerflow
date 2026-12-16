# LedgerFlow — Ledger Design

## Why a ledger, not just a balance column
A balance column can be overwritten; a ledger cannot be silently wrong.
Every financial effect is an append-only, balanced journal entry, so the
balance is always reconstructable from history, and any error is visible
as a specific entry that can be reversed — never edited.

## Posting rules
1. One business event = one journal entry (capture, refund, settlement,
   reversal), posted in the **same DB transaction** as the state change.
2. Every entry balances (Σ debits = Σ credits) in INR; `LedgerService`
   refuses unbalanced entries before saving.
3. One line = one debit OR one credit, never both, never negative
   (DB check constraint as well as code).
4. Posted entries are immutable: no update endpoint, no service mutates
   them. Corrections use a reversing entry with swapped sides.
5. Every entry carries `businessType` + `businessRef` (the payment or
   settlement id) so any posting can be traced to its cause.

## Postings
- Capture: Dr 1000 / Cr 2000 (net) / Cr 3000 (fee).
- Refund: Dr 2000 (net refund) / Dr 3000 (fee refund) / Cr 1000.
- Settlement: Dr 2000 (net) / Cr 4000 (net).
- Reversal: the original entry with debits/credits swapped.

## Balances
Balances are **derived**, never stored as a single mutable number:
`merchantLedger()` sums the Merchant Payable lines of a merchant's
payments' entries. The verification query in `JournalEntryRepository`
lists any unbalanced entry in the whole ledger (should always be empty).

## What the ledger does not do (v1)
- No multi-currency, no FX.
- No payout execution (Settlement Clearing holds the amount owed out).
- No interest, no chargebacks, no tax handling.
