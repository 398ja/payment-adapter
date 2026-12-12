-- payment-adapter#365: a partial dispute holds only the disputed amount, not the whole purchase.
--   disputed_amount_minor: the latest dispute's amount, in minor units. Null on rows disputed before
--   this column (or when the event carried no amount): the whole purchase is then held, as before.
--   backed = paid - refunded - disputed_amount while `disputed` is true (OPEN or LOST).
ALTER TABLE stripe_purchase ADD COLUMN IF NOT EXISTS disputed_amount_minor BIGINT;
