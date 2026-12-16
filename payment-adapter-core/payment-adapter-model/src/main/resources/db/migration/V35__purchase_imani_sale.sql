-- imani-wallet#834 (custody K4): the sale nonce (imani_sale) the checkout put on the session and
-- the PaymentIntent. purchase-issuer asks the stall to sign its issuance record for this sale, and
-- the till finds the PaymentIntent by it. Not a secret and not a payment id. Null on rows recorded
-- before this column, which the shop-record path refuses to mint (fail closed).
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS imani_sale VARCHAR(128);
