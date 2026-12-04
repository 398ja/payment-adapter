-- payment-adapter#351 / #352: fraud signals on card purchases.
--
-- V29, not V28: open PR #348 (PayPal instalment plans) already claims V28. If this lands first,
-- renumber whichever merges second so Flyway never meets an out-of-order version.

-- #351: an issuer's early fraud warning (radar.early_fraud_warning.created) on a purchase.
--   fraud_warning_at: when the first warning was recorded; null when none ever arrived.
--   fraud_warning_type: Stripe's fraud_type (e.g. made_with_stolen_card), for the stall and the operator.
--   fraud_warning_cleared_at: an operator accepted the risk (resolve on a parked row). Until then the
--   voucher verifies as at_risk; a dispute or refund supersedes it either way.
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS fraud_warning_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS fraud_warning_type VARCHAR(64);
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS fraud_warning_cleared_at TIMESTAMP WITH TIME ZONE;

-- #352: how the card was authenticated, one row per PaymentIntent, from charge.succeeded.
-- Its own table, keyed by payment_intent_id, because Stripe does not order events: charge.succeeded
-- routinely arrives before the checkout.session.completed that creates the stripe_purchase row.
CREATE TABLE IF NOT EXISTS stripe_charge_authentication (
    payment_intent_id       VARCHAR(255) PRIMARY KEY,
    charge_id               VARCHAR(255) NOT NULL,
    connected_account_id    VARCHAR(255),
    -- Stripe's payment_method_details.card.three_d_secure.result: authenticated, attempt_acknowledged,
    -- exempted, failed, not_supported, processing_error. Null when no 3DS ran at all.
    three_d_secure_result   VARCHAR(32),
    three_d_secure_version  VARCHAR(16),
    -- frictionless or challenge
    authentication_flow     VARCHAR(16),
    livemode                BOOLEAN      NOT NULL,
    recorded_at             TIMESTAMP WITH TIME ZONE NOT NULL
);
