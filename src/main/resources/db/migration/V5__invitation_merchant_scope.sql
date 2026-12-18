-- LedgerFlow V5: persist the merchant scope of a pending invitation.
--
-- V4 stored the invited Merchant Viewer's merchant list only in
-- application memory, so an app restart between invite and accept lost
-- the scope. The scope is now a comma-separated list of merchant UUIDs
-- on the invitation row itself, read back at acceptance.
ALTER TABLE tenant_invitations ADD COLUMN IF NOT EXISTS merchant_scope TEXT;
