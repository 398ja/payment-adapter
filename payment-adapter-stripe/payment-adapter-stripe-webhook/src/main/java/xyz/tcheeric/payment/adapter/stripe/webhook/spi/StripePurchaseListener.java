package xyz.tcheeric.payment.adapter.stripe.webhook.spi;

import java.util.Map;

/**
 * What follows a paid coupon purchase, decided outside this service.
 *
 * <p>A Stripe payment can mean more than one thing. Settling a mint quote is
 * one consequence and is hard-wired into {@code StripeWebhookHandler} because
 * it is this service's own business. A stall selling a coupon is a different
 * consequence of the same event, and it belongs to somebody else: issuing a
 * coupon needs custody of Nostr issuing keys, and a payments adapter is the
 * wrong place to acquire that.
 *
 * <p>So the handler says "this purchase was paid" and stops. What happens next
 * is an implementation of this interface, wired in by the deployment.
 *
 * <h2>What an implementation must guarantee</h2>
 *
 * <p><b>Record before acting.</b> The contract is "paid means owed": by the time
 * this returns normally, the obligation must be durable. Issuance may follow
 * later and may be retried; the debt may not be lost. Throwing means the record
 * did not happen, and the handler will mark the event failed so Stripe retries.
 *
 * <p><b>Be idempotent.</b> Stripe delivers more than once. The handler's
 * {@code ProcessedStripeWebhookEvent} table absorbs most repeats, but a
 * duplicate can still arrive before the first has been marked processed, and a
 * coupon cannot be un-minted.
 *
 * <p><b>Do not issue inline.</b> Minting a coupon means calling a gateway that
 * can be slow or down, and a webhook that waits for it is a webhook Stripe
 * times out and retries. Record the obligation, return, and discharge it
 * separately.
 *
 * <p>See {@code docs/adr/0001-coupon-purchases-are-direct-charges.md} and
 * {@code imani-wallet/docs/adr/0010-a-purchase-is-paid-before-it-is-issued.md}.
 */
public interface StripePurchaseListener {

    /**
     * A coupon purchase has been paid.
     *
     * @param purchase what was paid, by whom, and to which stall
     * @throws Exception to refuse the event, leaving it unprocessed for Stripe
     *                   to redeliver. Prefer throwing over swallowing: a lost
     *                   obligation is a customer who paid for nothing.
     */
    void onPurchasePaid(PaidPurchase purchase) throws Exception;

    /**
     * Money went back to the buyer, or the buyer disputed the charge
     * (payment-adapter#267, policy on #265).
     *
     * <p>Record it, durably and idempotently. A purchase not yet issued must
     * never be issued after this; one already issued keeps its coupon here,
     * and the facts are kept for whatever acts on them later (revocation,
     * operator attention). The default does nothing, for a listener that
     * predates refunds: the handler still acknowledges the event.
     *
     * @throws Exception to refuse the event so Stripe redelivers it. Only for
     *                   a failure to record, never for "no such purchase"
     */
    default void onPurchaseReversed(ReversedPurchase reversal) throws Exception {
    }

    /**
     * A dispute on a purchase's charge ended (imani-wallet#277). {@code won} restores the backing;
     * a loss keeps the purchase blocked. Idempotent. The default does nothing.
     *
     * @throws Exception to refuse the event so Stripe redelivers it
     */
    default void onPurchaseDisputeClosed(String eventId, String paymentIntentId, boolean won) throws Exception {
    }

    /**
     * The card issuer flagged a purchase's payment as likely fraud: an early fraud warning
     * (payment-adapter#351). Not a dispute yet, but about 40% become one.
     *
     * <p>Record it, durably and idempotently. A purchase not yet issued must not be issued
     * automatically after this; one already issued keeps its coupon, and the warning makes it
     * verify as {@code at_risk}. A warning never downgrades a purchase that is already disputed or
     * refunded. The default does nothing, for a listener that predates warnings.
     *
     * @throws Exception to refuse the event so Stripe redelivers it. Only for a failure to record
     */
    default void onPurchaseFraudWarning(FraudWarning warning) throws Exception {
    }

    /**
     * One early fraud warning on a purchase's charge.
     *
     * @param eventId            Stripe's event id
     * @param paymentIntentId    how the purchase is found
     * @param chargeId           the warned charge
     * @param connectedAccountId the stall's {@code acct_…}
     * @param fraudType          Stripe's {@code fraud_type}, e.g. {@code made_with_stolen_card}
     * @param actionable         false when Stripe says the charge is already refunded or disputed
     */
    record FraudWarning(
            String eventId,
            String paymentIntentId,
            String chargeId,
            String connectedAccountId,
            String fraudType,
            boolean actionable) {
    }

    /**
     * A refund or a dispute on a purchase's charge.
     *
     * @param eventId             Stripe's event id
     * @param paymentIntentId     how the purchase is found: the charge's {@code payment_intent}
     * @param chargeId            the charge, for an operator following the trail
     * @param connectedAccountId  the stall's {@code acct_…}
     * @param refundedAmountMinor cumulative {@code amount_refunded}, or null for a dispute
     * @param amountMinor         the charge's own amount, or the dispute's
     * @param disputed            true for {@code charge.dispute.created}
     * @param disputeId           the dispute's {@code dp_…}, for a dispute (#353)
     * @param disputeReason       Stripe's dispute {@code reason}, for a dispute (#353)
     * @param evidenceDueBy       {@code evidence_details.due_by}, for a dispute (#353)
     */
    record ReversedPurchase(
            String eventId,
            String paymentIntentId,
            String chargeId,
            String connectedAccountId,
            Long refundedAmountMinor,
            Long amountMinor,
            boolean disputed,
            String disputeId,
            String disputeReason,
            java.time.Instant evidenceDueBy) {

        /** A refund, or a dispute without its details. */
        public ReversedPurchase(String eventId, String paymentIntentId, String chargeId, String connectedAccountId,
                Long refundedAmountMinor, Long amountMinor, boolean disputed) {
            this(eventId, paymentIntentId, chargeId, connectedAccountId, refundedAmountMinor, amountMinor, disputed,
                    null, null, null);
        }
    }

    /**
     * One paid purchase, in the terms the consequence needs.
     *
     * @param eventId          Stripe's event id, stable across redeliveries and
     *                         so the natural idempotency key
     * @param checkoutSessionId the session that was paid
     * @param paymentIntentId  the payment intent, where the event carries one
     * @param connectedAccountId the stall's {@code acct_…} that was charged.
     *                         Present because a purchase is a DIRECT charge; a
     *                         platform charge never reaches this listener
     * @param amountMinor      what the customer paid, in minor units
     * @param currency         the presentment currency
     * @param metadata         what the session carried, including the buyer's
     *                         pubkey. Validated before the card was charged
     * @param livemode         false for test-mode traffic, so a consequence can
     *                         refuse to mint real value from a test payment
     * @param processor        whose payment this is, {@code stripe} or {@code paypal}
     *                         (V23, ADR 0002); a PayPal purchase rides the same ledger
     * @param stallPubkey      the stall, when the caller already knows it from its
     *                         own record (a PayPal checkout row). Null for Stripe,
     *                         where the listener resolves it from the account id
     */
    record PaidPurchase(
            String eventId,
            String checkoutSessionId,
            String paymentIntentId,
            String connectedAccountId,
            Long amountMinor,
            String currency,
            Map<String, String> metadata,
            boolean livemode,
            String processor,
            String stallPubkey) {

        /** A Stripe purchase: the stall is resolved from its connected account. */
        public PaidPurchase(String eventId, String checkoutSessionId, String paymentIntentId,
                String connectedAccountId, Long amountMinor, String currency, Map<String, String> metadata,
                boolean livemode) {
            this(eventId, checkoutSessionId, paymentIntentId, connectedAccountId, amountMinor, currency, metadata,
                    livemode, "stripe", null);
        }

        public boolean isPaypal() {
            return "paypal".equals(processor);
        }
    }
}
