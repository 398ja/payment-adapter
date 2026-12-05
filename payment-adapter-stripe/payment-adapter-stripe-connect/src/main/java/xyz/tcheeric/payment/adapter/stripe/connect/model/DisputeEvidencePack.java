package xyz.tcheeric.payment.adapter.stripe.connect.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;

/**
 * A stall's evidence for one disputed card purchase (payment-adapter#353), one section per Stripe
 * evidence field, ordered by the dispute reason, plus the same as one plain-text block to paste.
 *
 * @param paymentIntentId the purchase's {@code pi_…}
 * @param disputeId       Stripe's {@code dp_…}, or null when not recorded
 * @param reason          Stripe's dispute reason, or null when not recorded (no dispute yet, or before V31)
 * @param disputeStatus   {@code open}, {@code won}, {@code lost}, or null when never disputed
 * @param dueBy           the deadline to submit, or null when not recorded
 * @param overdue         true once {@code dueBy} has passed
 * @param sections        evidence by Stripe field
 * @param plainText       every section as one block, with the deadline and the gaps
 * @param gaps            what is not included and why, for the stall to add itself
 * @param buyerPubkey     the buyer's own wallet key (hex) for a purchase made in the Imani app, else null;
 *                        merchant-service looks its NIP-05 name up with it
 */
public record DisputeEvidencePack(
        @JsonProperty("payment_intent_id") String paymentIntentId,
        @JsonProperty("dispute_id") String disputeId,
        @JsonProperty("reason") String reason,
        @JsonProperty("dispute_status") String disputeStatus,
        @JsonProperty("due_by") Instant dueBy,
        @JsonProperty("overdue") boolean overdue,
        @JsonProperty("sections") List<Section> sections,
        @JsonProperty("plain_text") String plainText,
        @JsonProperty("gaps") List<String> gaps,
        @JsonProperty("buyer_pubkey") String buyerPubkey) {

    /** Without a buyer key (a gift, or no wallet). */
    public DisputeEvidencePack(String paymentIntentId, String disputeId, String reason, String disputeStatus,
            Instant dueBy, boolean overdue, List<Section> sections, String plainText, List<String> gaps) {
        this(paymentIntentId, disputeId, reason, disputeStatus, dueBy, overdue, sections, plainText, gaps, null);
    }

    /** One Stripe evidence field's text. */
    public record Section(
            @JsonProperty("stripe_field") String stripeField,
            @JsonProperty("title") String title,
            @JsonProperty("text") String text) {
    }

    /**
     * The Stripe dispute evidence TEXT fields the pack fills. Only text fields: Stripe's {@code receipt}
     * and {@code refund_policy} are file uploads, so the payment goes in {@code uncategorized_text} and
     * the policy in {@code refund_policy_disclosure}. Each name is a key {@code disputes.update} accepts.
     */
    public enum Field {
        PRODUCT_DESCRIPTION("product_description", "What was sold"),
        SERVICE_DATE("service_date", "Date of purchase"),
        ACCESS_ACTIVITY_LOG("access_activity_log", "Delivery and use"),
        REFUND_POLICY_DISCLOSURE("refund_policy_disclosure", "Refund policy and history"),
        CUSTOMER_EMAIL_ADDRESS("customer_email_address", "Buyer email"),
        UNCATEGORIZED_TEXT("uncategorized_text", "Payment, card authentication and timeline");

        private final String stripeName;
        private final String title;

        Field(String stripeName, String title) {
            this.stripeName = stripeName;
            this.title = title;
        }

        public String stripeName() {
            return stripeName;
        }

        public String title() {
            return title;
        }
    }
}
