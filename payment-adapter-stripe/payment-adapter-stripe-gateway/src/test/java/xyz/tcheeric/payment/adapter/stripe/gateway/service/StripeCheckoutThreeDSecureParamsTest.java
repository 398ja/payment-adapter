package xyz.tcheeric.payment.adapter.stripe.gateway.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties.ThreeDSecureMode;
import xyz.tcheeric.payment.adapter.stripe.gateway.model.StripeCheckoutRequest;
import xyz.tcheeric.payment.adapter.stripe.gateway.model.StripePlanCheckoutRequest;

/**
 * payment-adapter#352: what card authentication a checkout asks Stripe for, read from the real
 * params the client builds. An authenticated payment moves fraud-dispute liability to the issuer;
 * an exempted one leaves it with the stall, and voucher purchases sit in the low-value band Stripe
 * most often exempts.
 */
class StripeCheckoutThreeDSecureParamsTest {

    private static StripeGatewayProperties properties(ThreeDSecureMode mode) {
        StripeGatewayProperties properties = new StripeGatewayProperties();
        properties.setCheckoutExpirySeconds(900);
        if (mode != null) {
            properties.setThreeDSecure(mode);
        }
        return properties;
    }

    private static StripeCheckoutRequest purchase(Long applicationFee) {
        return StripeCheckoutRequest.builder()
                .quoteId("q-1").amount(2500).currency("gbp").description("Voucher")
                .successUrl("https://w/ok").cancelUrl("https://w/no")
                .connectedAccountId("acct_shop").applicationFeeMinor(applicationFee)
                .idempotencyKey("stripe:purchase:q-1").build();
    }

    @SuppressWarnings("unchecked")
    private static Object requestThreeDSecure(Map<String, Object> params) {
        Map<String, Object> options = (Map<String, Object>) params.get("payment_method_options");
        if (options == null) {
            return null;
        }
        Map<String, Object> card = (Map<String, Object>) options.get("card");
        return card == null ? null : card.get("request_three_d_secure");
    }

    // With nothing configured, every one-off checkout asks the issuer to authenticate when it can.
    @Test
    void oneOffCheckoutRequestsAnyByDefault() {
        Map<String, Object> params = new StripeSdkCheckoutClient(properties(null)).checkoutParams(purchase(null)).toMap();

        assertThat(requestThreeDSecure(params)).isEqualTo("any");
    }

    // CHALLENGE is passed through for a deployment that wants a visible step on every card.
    @Test
    void oneOffCheckoutPassesChallengeThrough() {
        Map<String, Object> params = new StripeSdkCheckoutClient(properties(ThreeDSecureMode.CHALLENGE))
                .checkoutParams(purchase(null)).toMap();

        assertThat(requestThreeDSecure(params)).isEqualTo("challenge");
    }

    // AUTOMATIC leaves the choice to Stripe and Radar, which is the behaviour before #352: no option sent.
    @Test
    void automaticSendsNoPaymentMethodOptions() {
        Map<String, Object> params = new StripeSdkCheckoutClient(properties(ThreeDSecureMode.AUTOMATIC))
                .checkoutParams(purchase(null)).toMap();

        assertThat(params).doesNotContainKey("payment_method_options");
    }

    // The 3DS option and the application fee live in different blocks; adding one must not drop the other.
    @SuppressWarnings("unchecked")
    @Test
    void applicationFeeSurvivesAlongsideThreeDSecure() {
        Map<String, Object> params = new StripeSdkCheckoutClient(properties(null)).checkoutParams(purchase(75L)).toMap();

        assertThat(requestThreeDSecure(params)).isEqualTo("any");
        assertThat(((Map<String, Object>) params.get("payment_intent_data")).get("application_fee_amount"))
                .isEqualTo(75L);
    }

    // A plan's first payment is a card payment like any other, so it gets the same request.
    @Test
    void planCheckoutRequestsTheConfiguredMode() {
        StripePlanCheckoutRequest plan = StripePlanCheckoutRequest.builder()
                .connectedAccountId("acct_farm").planId("plan-1").amountMinor(5000).currency("gbp")
                .description("Veg box").successUrl("https://w/ok").cancelUrl("https://w/no")
                .idempotencyKey("stripe:plan:plan-1").build();

        Map<String, Object> params = new StripeSdkCheckoutClient(properties(null)).planCheckoutParams(plan).toMap();

        assertThat(requestThreeDSecure(params)).isEqualTo("any");
    }

    // The property binds from its wire name, so `stripe.three-d-secure=automatic` in config is the escape hatch.
    @Test
    void modeParsesFromConfigValue() {
        assertThat(ThreeDSecureMode.valueOf("AUTOMATIC")).isEqualTo(ThreeDSecureMode.AUTOMATIC);
        assertThat(properties(null).getThreeDSecure()).isEqualTo(ThreeDSecureMode.ANY);
    }
}
