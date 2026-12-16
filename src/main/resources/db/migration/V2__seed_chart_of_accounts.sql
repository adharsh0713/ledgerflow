-- LedgerFlow V2: chart of accounts (the only seed data).
-- 1000 Processor Receivable (asset)   - what the simulated processor owes us
-- 2000 Merchant Payable   (liability) - what we owe merchants
-- 3000 Fee Revenue        (revenue)   - 2% fees earned
-- 4000 Settlement Clearing (liability)- settled amounts awaiting payout
INSERT INTO ledger_accounts (id, created_at, updated_at, code, name, type) VALUES
  (gen_random_uuid(), now(), now(), '1000', 'Processor Receivable', 'ASSET'),
  (gen_random_uuid(), now(), now(), '2000', 'Merchant Payable', 'LIABILITY'),
  (gen_random_uuid(), now(), now(), '3000', 'Fee Revenue', 'REVENUE'),
  (gen_random_uuid(), now(), now(), '4000', 'Settlement Clearing', 'LIABILITY')
ON CONFLICT (code) DO NOTHING;
