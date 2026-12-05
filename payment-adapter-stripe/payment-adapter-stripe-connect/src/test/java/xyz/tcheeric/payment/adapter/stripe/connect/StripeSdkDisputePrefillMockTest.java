package xyz.tcheeric.payment.adapter.stripe.connect;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * payment-adapter#353: {@link StripeSdkConnectClient#prefillDisputeEvidence} against a real stripe-mock,
 * so the retrieve and the {@code disputes.update} the SDK builds (path, {@code Stripe-Account},
 * {@code evidence[...]}, {@code submit=false}) are accepted by Stripe's own API schema.
 *
 * <p>Opt-in: set {@code STRIPE_MOCK_URL}, e.g. {@code http://localhost:12111}. stripe-mock's dispute
 * fixture is {@code warning_needs_response} with empty evidence, so every field is written.
 */
@EnabledIfEnvironmentVariable(named = "STRIPE_MOCK_URL", matches = "https?://.+")
class StripeSdkDisputePrefillMockTest {

    @Test
    void stagesEvidenceOnAConnectedAccountsDispute() {
        StripeGatewayProperties properties = new StripeGatewayProperties();
        properties.setSecretKey("sk_test_123");
        properties.setApiBase(System.getenv("STRIPE_MOCK_URL"));
        Map<String, String> evidence = new LinkedHashMap<>();
        evidence.put("uncategorized_text", "Payment and card authentication: ...");
        evidence.put("access_activity_log", "Voucher v1 was issued");
        evidence.put("product_description", "A prepaid digital voucher");
        evidence.put("service_date", "2026-11-01");
        evidence.put("refund_policy_disclosure", "Refunds are made when the voucher is returned unspent");
        evidence.put("customer_email_address", "buyer@example.com");

        var filled = new StripeSdkConnectClient(properties).prefillDisputeEvidence("acct_123", "dp_123", evidence);

        assertThat(filled).containsExactlyElementsOf(evidence.keySet());
    }
}
