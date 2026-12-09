-- Custody Phase 3 item 13: a wallet card purchase records the buyer's holder block (its NUT-20
-- quote key and lock key, public keys only), so purchase-issuer can forward it to customer-wallet.
-- Without it the gateway chooses the secrets, which a gateway set to refuse answers with a 400
-- after the buyer has paid.
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS holder_quote_pubkey VARCHAR(66);
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS holder_lock_key VARCHAR(66);
