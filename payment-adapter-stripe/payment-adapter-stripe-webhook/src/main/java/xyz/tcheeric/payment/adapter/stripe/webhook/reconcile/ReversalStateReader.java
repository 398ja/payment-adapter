package xyz.tcheeric.payment.adapter.stripe.webhook.reconcile;

import java.util.Optional;

/**
 * Reads what Stripe knows about a delivered purchase's money (payment-adapter#362): its cumulative
 * refund and its latest dispute. The reversal re-check compares this with the row, so a refund or a
 * dispute whose webhook was lost still reaches the card-backing guard.
 */
public interface ReversalStateReader {

    /**
     * @param accountId       the connected account the charge was made on
     * @param paymentIntentId the purchase's {@code pi_...}
     * @throws StripeReconcileException when Stripe cannot be read
     */
    ReversalState reversalState(String accountId, String paymentIntentId);

    /**
     * @param chargeId      the latest charge, null when the intent has none
     * @param amountMinor   the charge's amount
     * @param refundedMinor cumulative {@code amount_refunded}
     * @param dispute       the charge's most recent dispute, if any
     */
    record ReversalState(String chargeId, long amountMinor, long refundedMinor, Optional<LatestDispute> dispute) {

        public ReversalState {
            dispute = dispute == null ? Optional.empty() : dispute;
        }
    }

    /**
     * @param id          the {@code dp_...}
     * @param status      Stripe's raw {@code dispute.status}, mapped only by the webhook's own path
     * @param amountMinor the disputed amount
     */
    record LatestDispute(String id, String status, long amountMinor) {
    }
}
