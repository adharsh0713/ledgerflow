# LedgerFlow — Domain Model

## Entities

| Entity | Purpose | Key fields |
| --- | --- | --- |
| Merchant | Who gets paid | merchantCode (unique), name, email, status |
| Payment | One simulated payment | merchantReference (unique per merchant), amountPaise, status, capturedPaise, refundedPaise, feePaise, settlementBatch, version |
| PaymentAttempt | One processor attempt | type (AUTHORIZATION/CAPTURE/REFUND/VOID), status, amountPaise, reason |
| LedgerAccount | Chart of accounts | code (unique), name, type (ASSET/LIABILITY/REVENUE) |
| JournalEntry | One balanced posting | entryRef (unique), businessType, businessRef, currency, status=POSTED, postedAt |
| JournalEntryLine | One debit OR credit | debitPaise, creditPaise (one must be 0) |
| SettlementBatch | One merchant payout | batchRef (unique), periodStart/End, cutoffAt, status, gross/fee/refund/net, itemCount |
| SettlementItem | One payment in a batch | gross/fee/refund/net per payment |
| StatementImport | One imported file | fileHash (unique, SHA-256), fileName, total/matched/exception counts |
| StatementLine | One statement row | statementRef, paymentRef, amountPaise, currency, valueDate, status, matchedPaymentId |
| ReconciliationMatch | One exact match | statementLine, payment, matchType=EXACT |
| ReconciliationException | One discrepancy | type, severity, status, description, assignedTo, resolutionNotes, resolvedBy/At |
| IdempotencyRecord | Stored write result | idempotencyKey + merchantId + operation (unique), requestHash, responseBody |
| AuditLog | Append-only audit trail | actor, action, entityType, entityId, details |

## Relationships
- Merchant 1—* Payment; Payment 1—* PaymentAttempt.
- Payment *—0..1 SettlementBatch (via SettlementItem for the amounts).
- JournalEntry 1—* JournalEntryLine *—1 LedgerAccount.
- StatementImport 1—* StatementLine; StatementLine 0..1 ReconciliationMatch;
  StatementLine 0..* ReconciliationException; Payment 0..* ReconciliationException.

## Invariants (enforced in code AND in the DB)
1. Every journal entry balances: Σ debits = Σ credits, one currency (INR).
2. `capturedPaise <= amountPaise`; `refundedPaise <= capturedPaise`.
3. `merchantReference` unique per merchant; settlement batch unique per
   merchant per period; idempotency key unique per scope+operation;
   statement file hash unique.
4. A journal entry line is a debit OR a credit, never both, never negative.
5. Posted entries are immutable; corrections use reversing entries.
