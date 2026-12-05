package xyz.tcheeric.payment.adapter.stripe.webhook;

import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import xyz.tcheeric.payment.adapter.webhook.spi.WebhookPayload;

@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class StripeWebhookPayload implements WebhookPayload {

    private String eventId;
    private String eventType;
    private Instant eventTimestamp;
    private String rawPayload;
    private String quoteId;
    private String checkoutSessionId;
    private String paymentIntentId;
    private String chargeId;
    private Integer amountTotal;
    /** Refunded total in minor units (Stripe charge {@code amount_refunded}); set on charge.refunded. */
    private Integer refundedAmountMinor;
    private String currency;
    private boolean livemode;
    private String status;
    private String paymentStatus;
    /** {@code last_payment_error.decline_code} of a failed payment intent; mapped to a fixed reason, never a label as is. */
    private String declineCode;
    /** {@code last_payment_error.code} of a failed payment intent. */
    private String errorCode;

    /**
     * The connected account this event happened on, from the event's top-level
     * {@code account} field.
     *
     * <p>Present only for a DIRECT charge, which is what makes it the
     * discriminator between the two consequences a paid session can have: a
     * platform charge settles a mint quote, and an event carrying an account is
     * a stall selling a coupon. Stripe sets it on the event itself rather than
     * inside {@code data.object}, because it describes whose event it is.
     */
    private String connectedAccountId;

    /**
     * Everything the session carried, not just {@code quote_id}.
     *
     * <p>How a purchase names the buyer its coupon must reach, without a second
     * lookup and without the buyer typing a pubkey into a Stripe form.
     */
    private java.util.Map<String, String> metadata;

    /**
     * The subscription an {@code invoice.*} or {@code customer.subscription.*} event belongs to, or the one a
     * subscription-mode Checkout Session created. Null for one-off payments.
     */
    private String subscriptionId;

    /** {@code radar.early_fraud_warning}: Stripe's {@code fraud_type} (payment-adapter#351). */
    private String fraudType;

    /** {@code radar.early_fraud_warning}: false when the charge is already refunded or disputed. */
    private boolean fraudActionable;

    /** {@code charge.succeeded}: {@code payment_method_details.card.three_d_secure.result} (#352). */
    private String threeDSecureResult;

    /** {@code charge.succeeded}: the 3DS protocol version, e.g. {@code 2.2.0}. */
    private String threeDSecureVersion;

    /** {@code charge.succeeded}: {@code frictionless} or {@code challenge}. */
    private String authenticationFlow;

    /** {@code charge.succeeded}: {@code payment_method_details.card.brand} (#353). */
    private String cardBrand;

    /** {@code charge.succeeded}: {@code payment_method_details.card.last4} (#353). */
    private String cardLast4;

    /** {@code charge.dispute.*}: the dispute's own id ({@code dp_…}) (#353). */
    private String disputeId;

    /** {@code charge.dispute.*}: Stripe's {@code reason}, e.g. {@code fraudulent} (#353). */
    private String disputeReason;

    /** {@code charge.dispute.*}: {@code evidence_details.due_by}, the deadline to answer (#353). */
    private Instant disputeEvidenceDueBy;

    @Override
    public String getIdempotencyKey() {
        return eventId;
    }
}
