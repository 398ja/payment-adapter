-- imani-wallet#816 review: one row per card payment notice ever sent. The key is a hash of the fact
-- (purchase, kind, audience, refunded total or dispute status), never a Stripe event id, so two
-- deliveries of the same fact under different event ids, at the same time, send one notice.
CREATE TABLE IF NOT EXISTS card_payment_notice_sent (
    notice_id VARCHAR(32) PRIMARY KEY,
    sent_at TIMESTAMP WITH TIME ZONE NOT NULL
);
