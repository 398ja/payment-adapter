package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import com.stripe.exception.StripeException;
import com.stripe.model.Refund;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundCreateParams;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;

/**
 * {@code POST /api/v1/purchases/{eventId}/refund} (imani-wallet#834), for purchase-issuer only:
 * behind the same purchase API token as every route under {@link PurchaseApiTokenFilter#PROTECTED_PREFIX}.
 * Absent (404) unless {@code purchase.shop-record.refund-enabled=true}, which is off by default.
 *
 * <ul>
 *   <li>200: refunded now. 409: already refunded, or not a coupon-free Stripe purchase.</li>
 *   <li>404: no such purchase. 503: Stripe unavailable or the row changed; nothing moved.</li>
 * </ul>
 */
@RestController
@RequestMapping(PurchaseApiTokenFilter.PROTECTED_PREFIX)
@RequiredArgsConstructor
@ConditionalOnProperty(name = "purchase.shop-record.refund-enabled", havingValue = "true")
public class ShopRecordRefundController {

    private final ShopRecordRefunds refunds;

    @PostMapping("/{eventId}/refund")
    public ResponseEntity<Void> refund(@PathVariable String eventId) {
        ShopRecordRefunds.Result result;
        try {
            result = refunds.refund(eventId);
        } catch (OptimisticLockingFailureException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return switch (result) {
            case REFUNDED -> ResponseEntity.ok().build();
            case ALREADY_REFUNDED, NOT_ALLOWED -> ResponseEntity.status(HttpStatus.CONFLICT).build();
            case UNKNOWN_PURCHASE -> ResponseEntity.notFound().build();
            case UNAVAILABLE -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        };
    }

    /** The service and its Stripe seam, only when the route is on. */
    @Configuration
    @ConditionalOnProperty(name = "purchase.shop-record.refund-enabled", havingValue = "true")
    public static class Wiring {
        @Bean
        public ShopRecordRefunds shopRecordRefunds(StripePurchaseRepository purchases, StripeGatewayProperties properties) {
            return new ShopRecordRefunds(purchases, (accountId, paymentIntentId, idempotencyKey) -> {
                try {
                    Refund refund = Refund.create(
                            RefundCreateParams.builder()
                                    .setPaymentIntent(paymentIntentId)
                                    .setReason(RefundCreateParams.Reason.REQUESTED_BY_CUSTOMER)
                                    .putMetadata("imani_reason", "shop_record_timeout")
                                    .build(),
                            RequestOptions.builder()
                                    .setApiKey(properties.getSecretKey())
                                    .setStripeAccount(accountId)
                                    .setIdempotencyKey(idempotencyKey)
                                    .setConnectTimeout(5_000)
                                    .setReadTimeout(20_000)
                                    .build());
                    return refund.getAmount() == null ? 0L : refund.getAmount();
                } catch (StripeException e) {
                    throw new ShopRecordRefunds.RefundFailed("stripe refund failed", e);
                }
            });
        }
    }
}
