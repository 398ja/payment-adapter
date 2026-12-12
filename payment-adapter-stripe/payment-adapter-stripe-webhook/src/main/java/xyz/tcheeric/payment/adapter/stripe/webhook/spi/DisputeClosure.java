package xyz.tcheeric.payment.adapter.stripe.webhook.spi;

import java.util.Locale;

/**
 * What a dispute's status means for a purchase's backing (payment-adapter#364). The ONE place a
 * Stripe dispute status is interpreted: the webhook and the reconciler both hand the raw status to
 * {@link StripePurchaseListener#onPurchaseDisputeClosed(String, String, String)}, which maps it here.
 */
public enum DisputeClosure {
    /** {@code won}, or an inquiry closed as {@code warning_closed}: the merchant kept the money. */
    RESTORED,
    /** {@code lost}: the disputed amount is gone. */
    LOST,
    /** Still being fought ({@code warning_needs_response}, {@code under_review}...): keep the block. */
    STILL_OPEN,
    /** Anything Stripe adds later. Fails closed: the block stays and an operator is told. */
    UNKNOWN;

    /**
     * Maps a Stripe dispute status. Case-insensitive; null and blank are {@link #UNKNOWN}.
     *
     * @param stripeStatus {@code dispute.status} as Stripe sends it
     */
    public static DisputeClosure ofStripeStatus(String stripeStatus) {
        if (stripeStatus == null) {
            return UNKNOWN;
        }
        return switch (stripeStatus.trim().toLowerCase(Locale.ROOT)) {
            case "won", "warning_closed" -> RESTORED;
            case "lost" -> LOST;
            case "warning_needs_response", "warning_under_review", "needs_response", "under_review" -> STILL_OPEN;
            default -> UNKNOWN;
        };
    }
}
