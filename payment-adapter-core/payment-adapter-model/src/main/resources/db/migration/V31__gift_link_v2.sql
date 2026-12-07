-- Custody phase 3, item 14 (T9): an email gift's link secret never reaches Imani.
-- A v2 draft carries the link's PUBLIC key (link_pubkey) and the mail half of the split secret
-- (mail_half, not a key on its own) in place of sealed_secret. mail_half is scrubbed with the seal.
-- sealed_secret stays for v1 drafts until they are gone; a later forward migration drops it.
ALTER TABLE purchase_draft ADD COLUMN IF NOT EXISTS link_pubkey VARCHAR(64);
ALTER TABLE purchase_draft ADD COLUMN IF NOT EXISTS mail_half VARCHAR(64);
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS link_pubkey VARCHAR(64);
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS mail_half VARCHAR(64);
