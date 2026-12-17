package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.annotation.Transactional;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;

/**
 * imani-wallet#834 (custody K4): refunds a card purchase its stall never signed an issuance record
 * for, inside the 15 minutes purchase-issuer waits. Nothing was minted for it, and nothing will be.
 *
 * <p>Only a purchase with NO coupon may be refunded here: OWED, NEEDS_ATTENTION or BLOCKED, with no
 * voucher recorded, a Stripe {@code pi_} and a connected account. ISSUING (a mint may be in flight),
 * ISSUED and DISCHARGED are refused, so this can never take the money back from under a coupon.
 * The refund runs on the stall's connected account (direct charge) under an idempotency key per
 * purchase, so a retried call refunds once.
 */
@Slf4j
@RequiredArgsConstructor
public class ShopRecordRefunds {

    /** Stripe, behind a seam so tests never call it. */
    public interface RefundSource {
        /** Refunds the PaymentIntent in full on {@code accountId}; returns the refunded amount. */
        long refundInFull(String accountId, String paymentIntentId, String idempotencyKey) throws RefundFailed;
    }

    /** Stripe refused or could not be reached. Nothing changed on the row. */
    public static class RefundFailed extends Exception {
        public RefundFailed(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public enum Result { REFUNDED, ALREADY_REFUNDED, NOT_ALLOWED, UNKNOWN_PURCHASE, UNAVAILABLE }

    private final StripePurchaseRepository purchases;
    private final RefundSource stripe;

    @Transactional
    public Result refund(String eventId) {
        // Locked: the status read below and the save after Stripe are one atomic transition.
        Optional<StripePurchase> found = purchases.lockByEventId(eventId);
        if (found.isEmpty()) {
            return Result.UNKNOWN_PURCHASE;
        }
        StripePurchase row = found.get();
        if (row.getStatus() == StripePurchase.Status.REFUNDED) {
            return Result.ALREADY_REFUNDED;
        }
        boolean couponFree = row.getVoucherId() == null
                && (row.getStatus() == StripePurchase.Status.OWED
                        || row.getStatus() == StripePurchase.Status.NEEDS_ATTENTION
                        || row.getStatus() == StripePurchase.Status.BLOCKED);
        String pi = row.getPaymentIntentId();
        if (!couponFree || pi == null || !pi.startsWith("pi_") || row.getConnectedAccountId() == null
                || !StripePurchase.PROCESSOR_STRIPE.equals(row.getProcessor())) {
            return Result.NOT_ALLOWED;
        }
        long refunded;
        try {
            refunded = stripe.refundInFull(row.getConnectedAccountId(), pi, "imani-834-shop-record-refund:" + eventId);
        } catch (RefundFailed e) {
            // No payment id in the log line: the event id is enough to find the row.
            log.warn("Shop-record refund for purchase {} failed at Stripe; nothing changed", eventId);
            return Result.UNAVAILABLE;
        }
        row.setStatus(StripePurchase.Status.REFUNDED);
        row.setRefundedAmountMinor(refunded);
        row.setLastFailure("shop_record_timeout: the stall did not sign an issuance record; refunded, nothing minted");
        purchases.save(row);
        log.info("Purchase {} refunded: no shop-signed issuance record (imani-wallet#834)", eventId);
        return Result.REFUNDED;
    }
}
