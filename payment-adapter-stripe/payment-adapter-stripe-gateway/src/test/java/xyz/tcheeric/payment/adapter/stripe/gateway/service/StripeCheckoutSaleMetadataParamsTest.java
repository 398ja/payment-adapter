package xyz.tcheeric.payment.adapter.stripe.gateway.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;
import xyz.tcheeric.payment.adapter.stripe.gateway.model.StripeCheckoutRequest;

/**
 * imani-wallet#834. The till finds its sale's PaymentIntent by {@code metadata.imani_sale} with a key
 * that cannot read Checkout Sessions, so the nonce must be on the PI itself, and only when the flag is on.
 */
class StripeCheckoutSaleMetadataParamsTest {

    private static Map<String, Object> params(boolean flag, Long applicationFee, Map<String, String> metadata) {
        StripeGatewayProperties properties = new StripeGatewayProperties();
        properties.setCheckoutExpirySeconds(900);
        properties.setPiSaleMetadata(flag);
        StripeCheckoutRequest request = StripeCheckoutRequest.builder()
                .quoteId("q-1").amount(2500).currency("gbp").description("Voucher")
                .successUrl("https://w/ok").cancelUrl("https://w/no")
                .connectedAccountId("acct_shop").applicationFeeMinor(applicationFee)
                .metadata(metadata).idempotencyKey("stripe:purchase:q-1").build();
        return new StripeSdkCheckoutClient(properties).checkoutParams(request).toMap();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> piMetadata(Map<String, Object> params) {
        Map<String, Object> pi = (Map<String, Object>) params.get("payment_intent_data");
        return pi == null ? null : (Map<String, Object>) pi.get("metadata");
    }

    @Test
    void flagOnPutsTheSaleOnThePaymentIntent() {
        Map<String, Object> params = params(true, null, Map.of("imani_sale", "sale-1", "buyer_pubkey", "ab"));

        assertThat(piMetadata(params)).isEqualTo(Map.of("imani_sale", "sale-1"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void flagOnKeepsTheApplicationFeeAlongsideTheSale() {
        Map<String, Object> params = params(true, 125L, Map.of("imani_sale", "sale-1"));

        Map<String, Object> pi = (Map<String, Object>) params.get("payment_intent_data");
        assertThat(pi.get("application_fee_amount")).isEqualTo(125L);
        assertThat(piMetadata(params)).isEqualTo(Map.of("imani_sale", "sale-1"));
    }

    @Test
    void flagOffLeavesThePaymentIntentAsBefore() {
        assertThat(params(false, null, Map.of("imani_sale", "sale-1")).get("payment_intent_data")).isNull();
        assertThat(piMetadata(params(false, 125L, Map.of("imani_sale", "sale-1")))).isNull();
    }

    @Test
    void flagOnWithoutASaleAddsNothing() {
        assertThat(params(true, null, Map.of("buyer_pubkey", "ab")).get("payment_intent_data")).isNull();
        assertThat(params(true, null, Map.of("imani_sale", " ")).get("payment_intent_data")).isNull();
    }
}
