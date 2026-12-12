package xyz.tcheeric.payment.adapter.stripe.webhook.reconcile;

import com.stripe.exception.RateLimitException;
import com.stripe.exception.StripeException;
import com.stripe.model.Dispute;
import com.stripe.net.RequestOptions;
import com.stripe.param.DisputeListParams;
import java.util.Comparator;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;

/** {@link DisputeStatusSource} over stripe-java, on the stall's connected account. */
@RequiredArgsConstructor
public class StripeSdkDisputeStatusSource implements DisputeStatusSource {

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_NETWORK_RETRIES = 2;
    private static final long DISPUTES_PER_PAYMENT = 10L;

    private final StripeGatewayProperties properties;

    @Override
    public Optional<String> latestDisputeStatus(String accountId, String paymentIntentId) {
        try {
            return Dispute.list(DisputeListParams.builder()
                            .setPaymentIntent(paymentIntentId)
                            .setLimit(DISPUTES_PER_PAYMENT)
                            .build(), options(accountId))
                    .getData().stream()
                    .max(Comparator.comparing(dispute -> dispute.getCreated() == null ? 0L : dispute.getCreated()))
                    .map(Dispute::getStatus);
        } catch (StripeException e) {
            throw new StripeReconcileException("Could not list disputes of " + paymentIntentId + " on " + accountId
                    + ": " + e.getMessage(), e, e instanceof RateLimitException);
        }
    }

    private RequestOptions options(String accountId) {
        return properties.requestOptions()
                .setApiKey(properties.getSecretKey())
                .setStripeAccount(accountId)
                .setConnectTimeout(CONNECT_TIMEOUT_MS)
                .setReadTimeout(READ_TIMEOUT_MS)
                .setMaxNetworkRetries(MAX_NETWORK_RETRIES)
                .build();
    }
}
