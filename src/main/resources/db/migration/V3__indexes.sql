-- LedgerFlow V3: indexes on the major query paths.
CREATE INDEX idx_payments_merchant_status ON payments (merchant_id, status);
CREATE INDEX idx_payments_reference ON payments (merchant_reference);
CREATE INDEX idx_payments_captured_at ON payments (captured_at);
CREATE INDEX idx_payments_settlement_batch ON payments (settlement_batch_id);
CREATE INDEX idx_attempts_payment ON payment_attempts (payment_id);
CREATE INDEX idx_journal_business_ref ON journal_entries (business_ref);
CREATE INDEX idx_journal_lines_entry ON journal_entry_lines (journal_entry_id);
CREATE INDEX idx_journal_lines_account ON journal_entry_lines (ledger_account_id);
CREATE INDEX idx_settlement_items_batch ON settlement_items (settlement_batch_id);
CREATE INDEX idx_settlement_items_payment ON settlement_items (payment_id);
CREATE INDEX idx_statement_lines_import ON statement_lines (statement_import_id);
CREATE INDEX idx_statement_lines_payment_ref ON statement_lines (payment_ref);
CREATE INDEX idx_exc_status_type ON reconciliation_exceptions (status, type);
CREATE INDEX idx_audit_entity ON audit_logs (entity_type, entity_id);
