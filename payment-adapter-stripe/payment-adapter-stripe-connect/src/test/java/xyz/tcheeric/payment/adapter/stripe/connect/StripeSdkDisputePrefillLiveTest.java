package xyz.tcheeric.payment.adapter.stripe.connect;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * payment-adapter#353: {@link StripeSdkConnectClient#prefillDisputeEvidence} against Stripe's real test
 * mode, on a dispute raised with the dispute test card ({@code pm_card_createDispute}).
 *
 * <p>Opt-in, and only ever with a test key: {@code STRIPE_TEST_SECRET_KEY} ({@code sk_test_}/{@code rk_test_}),
 * {@code STRIPE_TEST_DISPUTE_ACCOUNT} (the connected {@code acct_}) and {@code STRIPE_TEST_DISPUTE_ID}. Use a
 * fresh dispute: the first call fills the blank fields, the second must change nothing.
 */
@EnabledIfEnvironmentVariable(named = "STRIPE_TEST_SECRET_KEY", matches = "(sk|rk)_test_.+")
@EnabledIfEnvironmentVariable(named = "STRIPE_TEST_DISPUTE_ID", matches = ".+")
class StripeSdkDisputePrefillLiveTest {

    @Test
    void fillsBlankFieldsOnceAndNeverOverwrites() {
        StripeGatewayProperties properties = new StripeGatewayProperties();
        properties.setSecretKey(System.getenv("STRIPE_TEST_SECRET_KEY"));
        String account = System.getenv("STRIPE_TEST_DISPUTE_ACCOUNT");
        String dispute = System.getenv("STRIPE_TEST_DISPUTE_ID");
        Map<String, String> evidence = new LinkedHashMap<>();
        evidence.put("uncategorized_text", "Payment and card authentication: test pack for #353");
        evidence.put("product_description", "A prepaid digital voucher");
        evidence.put("refund_policy_disclosure", "Refunds are made when the voucher is returned unspent");

        var client = new StripeSdkConnectClient(properties);
        var first = client.prefillDisputeEvidence(account, dispute, evidence);
        var second = client.prefillDisputeEvidence(account, dispute, evidence);

        assertThat(first).containsExactlyElementsOf(evidence.keySet());
        assertThat(second).isEmpty();
    }
}
