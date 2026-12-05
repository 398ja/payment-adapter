package xyz.tcheeric.payment.adapter.stripe.connect;

import com.stripe.model.Event;

public interface StripeConnectClient {

    StripeAccountSnapshot createConnectedAccount(String merchantPubkey, String country);

    StripeAccountSnapshot retrieveAccount(String stripeAccountId);

    String createOnboardingLink(String stripeAccountId, String returnUrl, String refreshUrl);

    /**
     * The Stripe page a farm opens to connect its own account. {@code scope} is always {@code read_write}:
     * Stripe refuses anything else for a platform.
     */
    String oauthAuthorizeUrl(String clientId, String redirectUri, String state);

    /**
     * Turns the one-time authorization code into the connected account's id. <b>Makes exactly one attempt</b>:
     * Stripe revokes the connection if a code is used twice, so a retry after a timeout would undo the very
     * connection it was trying to make.
     *
     * @throws xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException
     *         {@code OAUTH_CODE_REJECTED} when Stripe refuses the code, {@code STRIPE_API_ERROR} otherwise
     */
    String exchangeOAuthCode(String code);

    /**
     * Removes Imani from an OAuth-connected account's connected apps, so Imani's platform key can no longer act on
     * it. Used on Stop for accounts the stall owned before connecting.
     *
     * @throws xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException when Stripe refuses or
     *         cannot be reached
     */
    void deauthorize(String clientId, String stripeAccountId);

    Event constructWebhookEvent(String payload, String signatureHeader, String webhookSecret);

    /**
     * Read a PaymentIntent on a connected account ({@code Stripe-Account}). Empty when that account
     * has no such PaymentIntent, which is also how Stripe answers for one that belongs elsewhere.
     *
     * @throws xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException when
     *         Stripe could not be asked
     */
    java.util.Optional<PaymentIntentSnapshot> retrievePaymentIntent(String stripeAccountId, String paymentIntentId);

    /**
     * payment-adapter#353: stage evidence on a connected account's dispute without submitting it
     * ({@code submit=false}); the stall reviews and submits in its own dashboard. Only fields the
     * dispute's evidence does not already hold are written, so nothing the stall typed is overwritten.
     *
     * @param evidence Stripe evidence text field name to text
     * @return the field names written
     * @throws xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException
     *         {@code DISPUTE_NOT_OPEN} when the dispute no longer takes evidence, or when Stripe
     *         could not be asked
     */
    default java.util.List<String> prefillDisputeEvidence(String stripeAccountId, String disputeId,
            java.util.Map<String, String> evidence) {
        throw new UnsupportedOperationException("dispute evidence prefill is not supported by this client");
    }

    /**
     * #353: the email the buyer gave Stripe for a payment on the stall's own account (the card's
     * billing email, the receipt email, or the one typed on the Checkout page), read on demand and
     * never stored. Empty when Stripe holds none or could not be asked: the pack then says where to
     * find it, so a Stripe blip never blocks the pack.
     */
    default java.util.Optional<String> paymentEmail(String stripeAccountId, String paymentIntentId) {
        return java.util.Optional.empty();
    }
}
