-- imani-wallet#834 (review of payment-adapter#377, H1): one sale nonce names one purchase per stall.
-- The nonce is chosen by payment-adapter under shop records, so a collision is never expected. This
-- makes a second row under one nonce impossible rather than merely unlikely. Rows without a nonce are
-- unaffected: NULLs never collide in a unique index (PostgreSQL and H2 alike).
CREATE UNIQUE INDEX IF NOT EXISTS ux_stripe_purchase_account_imani_sale
    ON stripe_purchase (connected_account_id, imani_sale);
