package xyz.tcheeric.payment.adapter.stripe.webhook.reconcile;

import java.util.Optional;

/** Reads a payment's latest dispute status from Stripe (payment-adapter#364 fix-up). */
public interface DisputeStatusSource {

    /**
     * @return Stripe's raw {@code dispute.status} of the newest dispute on the PaymentIntent, empty when none
     * @throws StripeReconcileException when Stripe cannot be read
     */
    Optional<String> latestDisputeStatus(String accountId, String paymentIntentId);
}
