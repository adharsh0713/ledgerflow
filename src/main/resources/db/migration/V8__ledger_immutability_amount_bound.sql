-- LedgerFlow V8: posted-journal immutability + payment amount upper bound
-- (Phase 5, security hardening).
--
-- 1. LEDGER IMMUTABILITY (matrix "Ledger integrity", audit §2 item 9).
--    Posted journal entries and their lines were immutable by convention
--    only ("no update endpoint and no service mutates a posted entry",
--    JournalEntry.java). That is now enforced in the database, mirroring
--    the V4 audit-log trigger (forbid_audit_mutation): any UPDATE or
--    DELETE on journal_entries or journal_entry_lines raises. Corrections
--    are made only with a new reversing / compensating entry
--    (LedgerService.postReversal), never by editing a posted row.
--
-- 2. AMOUNT UPPER BOUND (matrix "Financial amount integrity", audit §2
--    item 7). Money.feeFor computes (amount * 2 + 50) / 100, which
--    overflows a long near Long.MAX_VALUE, and there was no upper bound
--    anywhere (@Min(1) only). The bound is 10,000,000,000 paise
--    (Rs 10,00,00,000 = Rs 10 crore) per payment: far above any plausible
--    single merchant payment in this simulated processor, and far below
--    any overflow (fee arithmetic stays safe past 10^18; even summing
--    100,000 max-size payments stays below Long.MAX_VALUE). Enforced in
--    three places: Money.MAX_AMOUNT_PAISE (application), @Max on the
--    request DTOs (API validation), and this CHECK constraint (database).
--    See docs/ACCOUNTING_POLICY.md for the rationale.
--
-- Migration-ordering rule: V8 adds NO composite foreign keys, so there
-- is no ordering hazard (verified by reading the whole migration).
-- RLS note: this migration is DDL plus a pre-check that READS payments.
-- The pre-check loops over tenants (the tenants table has no RLS) and
-- sets app.tenant_id per tenant first, because FORCE RLS would otherwise
-- hide every row from the migrating session and the check would be
-- vacuous. The constraint itself never deletes or changes a row: if any
-- live payment exceeds the bound the migration aborts loudly and the
-- operator must resolve it before migrating.
-- Backfill: none. The CHECK is validated against existing rows by
-- Postgres; the pre-check reports the count first so the failure is
-- actionable instead of a cryptic constraint error.

-- --------------------------------------------- 1. amount upper bound
DO $$
DECLARE
    t record;
    over_count int := 0;
BEGIN
    FOR t IN SELECT id FROM tenants LOOP
        PERFORM set_config('app.tenant_id', t.id::text, true);
        SELECT count(*) INTO over_count FROM payments
            WHERE amount_paise > 10000000000;
        IF over_count > 0 THEN
            RAISE EXCEPTION 'V8 blocked: % payment(s) in tenant % exceed the 10,000,000,000 paise (Rs 10 crore) single-payment bound; resolve them before migrating', over_count, t.id;
        END IF;
    END LOOP;
END $$;

ALTER TABLE payments
    ADD CONSTRAINT chk_payment_amount_max CHECK (amount_paise <= 10000000000);

-- --------------------------------------- 2. journal immutability trigger
CREATE OR REPLACE FUNCTION forbid_journal_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'journal entries are immutable once posted; correct with a reversing entry, never by editing a posted row';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_journal_entries_immutable ON journal_entries;
CREATE TRIGGER trg_journal_entries_immutable
    BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION forbid_journal_mutation();

DROP TRIGGER IF EXISTS trg_journal_entry_lines_immutable ON journal_entry_lines;
CREATE TRIGGER trg_journal_entry_lines_immutable
    BEFORE UPDATE OR DELETE ON journal_entry_lines
    FOR EACH ROW EXECUTE FUNCTION forbid_journal_mutation();
