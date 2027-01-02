-- Statement-match dedupe backstop: a payment can be matched by at
-- most one statement line per tenant. The application already skips
-- already-matched payments (LF-009); this constraint closes the
-- concurrent different-file import race at the database.
-- Existing duplicate matches (possible before LF-009) are derived
-- data: keep the earliest match per tenant/payment, drop the rest,
-- so the unique index can be created without failing the deploy.
DELETE FROM reconciliation_matches m
USING reconciliation_matches keep
WHERE m.tenant_id = keep.tenant_id
  AND m.payment_id = keep.payment_id
  AND (m.created_at > keep.created_at
       OR (m.created_at = keep.created_at AND m.id > keep.id));

CREATE UNIQUE INDEX IF NOT EXISTS uq_reconciliation_match_tenant_payment
    ON reconciliation_matches (tenant_id, payment_id);
