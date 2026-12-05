-- payment-adapter#353: what a stall needs to answer a card dispute in time.
--
-- From charge.dispute.created (data.object is the dispute):
--   dispute_id:                Stripe's dp_ id, so the stall can find it in its dashboard.
--   dispute_reason:            Stripe's reason (fraudulent, product_not_received, ...), which orders the
--                              evidence pack.
--   dispute_evidence_due_by:   evidence_details.due_by. An unanswered dispute is lost by default.
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS dispute_id VARCHAR(255);
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS dispute_reason VARCHAR(64);
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS dispute_evidence_due_by TIMESTAMP WITH TIME ZONE;

-- When the coupon was minted (the first voucher_id recorded): proof of delivery in the evidence pack.
-- Null for rows minted before V31.
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS voucher_issued_at TIMESTAMP WITH TIME ZONE;

-- From charge.succeeded, beside the 3DS outcome (#352): which card paid, as the issuer will name it.
-- Brand and last four only; never the full number (Stripe never sends it).
ALTER TABLE stripe_charge_authentication ADD COLUMN IF NOT EXISTS card_brand VARCHAR(32);
ALTER TABLE stripe_charge_authentication ADD COLUMN IF NOT EXISTS card_last4 VARCHAR(4);
