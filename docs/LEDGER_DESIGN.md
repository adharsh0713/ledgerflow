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
Balances are **derived**, never stored as a single mutable number.
Since Phase 3, `merchantLedger()` gets the balance from a single SQL
aggregate (`JournalEntryRepository.merchantPayableBalance`, an EXISTS
query over Merchant Payable lines for the merchant's payment and
batch refs) and returns one page of entries
(`findMerchantEntries`, `ORDER BY posted_at, id`, default size 100).
The old path loaded up to 1,000 payments' entries plus all their
lines into heap and summed in Java — on the 10,000-payment benchmark
it returned 23,609,925 paise for a merchant whose true aggregate is
399,596,299 paise, because it truncated at the first 1,000 payments
(measured 2026-12-06, see BENCHMARKS.md). The aggregate is the
balance regardless of which page of entries is requested; entries are
paged, the balance is not. Adjustment entries keyed by an adjustment
id (not a payment or batch id) remain excluded, exactly as before.
Payment entries are keyed by payment id; settlement and payout
entries are keyed by batch id. Omitting the batch-keyed entries used
to leave the payable balance at its pre-settlement figure after a
settlement; that was fixed 2026-12-06 (see `LedgerServiceTest`).
The verification query in `JournalEntryRepository`
lists any unbalanced entry in the whole ledger (should always be empty).

## What the ledger does not do (v1)
- No multi-currency, no FX.
- No real bank payout: the payout lifecycle is simulated (attempts with
  `simulateFailure`, one payout posting on the single SUCCEEDED attempt);
  Settlement Clearing holds the amount owed out until then.
- No interest, no chargebacks, no tax handling.
