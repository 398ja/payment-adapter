package xyz.tcheeric.payment.adapter.test.e2e.flow;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import xyz.tcheeric.payment.adapter.core.client.PaymentClient;
import xyz.tcheeric.payment.adapter.core.client.QuoteClient;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripeChargeAuthentication;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripeChargeAuthenticationRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.StripeWebhookHandler;
import xyz.tcheeric.payment.adapter.stripe.webhook.StripeWebhookPayload;
import xyz.tcheeric.payment.adapter.stripe.webhook.gifting.Nip98Verifier;
import xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseStateController;
import xyz.tcheeric.payment.adapter.stripe.webhook.purchase.RecordingPurchaseListener;
import xyz.tcheeric.payment.adapter.test.e2e.BaseE2ETest;
import xyz.tcheeric.payment.adapter.webhook.spi.WebhookResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * payment-adapter#351 and #352 end to end on Postgres: raw Stripe JSON through the real handler and
 * listener into the database, then out through the purchase-state API a wallet or console reads.
 */
class StripeFraudSignalsE2ETest extends BaseE2ETest {

    private static final String ACCOUNT = "acct_1E2eStall";
    private static final String CONSOLE = "console-token-e2e";

    @Autowired private StripePurchaseRepository purchases;
    @Autowired private ConnectedStripeAccountRepository accounts;
    @Autowired private StripeChargeAuthenticationRepository authentications;

    private StripeWebhookHandler handler;
    private PurchaseStateController state;

    @BeforeEach
    void setUp() {
        cleanDatabase();
        purchases.deleteAll();
        authentications.deleteAll();
        handler = new StripeWebhookHandler(processedStripeWebhookEventRepository, stripePaymentReferenceRepository,
                new QuoteClient(), new PaymentClient(), (raw, sig) -> {
                });
        handler.setPurchaseListener(new RecordingPurchaseListener(purchases, accounts));
        handler.setChargeAuthenticationRepository(authentications);
        state = new PurchaseStateController(purchases, new Nip98Verifier(), List.of(),
                new PurchaseStateController.Credentials(null, CONSOLE, null, null));
    }

    // A warning before issue parks the purchase so it is never minted, and the API shows it at risk.
    @Test
    void aWarningBeforeIssueParksThePurchase() {
        purchases.save(purchase("pi_e2e_owed", StripePurchase.Status.OWED, null));

        WebhookResult result = deliver(efw("evt_e2e_efw_1", "pi_e2e_owed"));

        StripePurchase row = purchases.findByPaymentIntentId("pi_e2e_owed").orElseThrow();
        assertThat(result.processed()).isTrue();
        assertThat(row.getStatus()).isEqualTo(StripePurchase.Status.NEEDS_ATTENTION);
        assertThat(row.getAttentionReason()).isEqualTo(StripePurchase.AttentionReason.FRAUD_WARNING_BEFORE_ISSUE);
        assertThat(atRisk("pi_e2e_owed")).isTrue();
    }

    // After issue the coupon is kept, but reads as at risk; Stripe's redelivery changes nothing.
    @Test
    void aWarningAfterIssueMarksTheVoucherAtRisk() {
        purchases.save(purchase("pi_e2e_issued", StripePurchase.Status.DISCHARGED, "voucher-e2e"));

        deliver(efw("evt_e2e_efw_2", "pi_e2e_issued"));
        Instant first = purchases.findByPaymentIntentId("pi_e2e_issued").orElseThrow().getFraudWarningAt();
        deliver(efw("evt_e2e_efw_3", "pi_e2e_issued"));

        StripePurchase row = purchases.findByPaymentIntentId("pi_e2e_issued").orElseThrow();
        assertThat(row.getStatus()).isEqualTo(StripePurchase.Status.DISCHARGED);
        assertThat(row.getFraudWarningAt()).isEqualTo(first);
        assertThat(atRisk("pi_e2e_issued")).isTrue();
    }

    // The 3DS result from charge.succeeded lands in its table, even before the purchase row exists.
    @Test
    void chargeSucceededStoresTheThreeDSecureOutcome() {
        deliver("""
                {"id":"evt_e2e_ch","type":"charge.succeeded","created":1733300000,"livemode":false,"account":"%s",
                 "data":{"object":{"id":"ch_e2e","object":"charge","amount":2500,"currency":"gbp",
                   "payment_intent":"pi_e2e_3ds","status":"succeeded",
                   "payment_method_details":{"type":"card","card":{"three_d_secure":
                     {"authentication_flow":"challenge","result":"authenticated","version":"2.2.0"}}}}}}
                """.formatted(ACCOUNT));

        StripeChargeAuthentication row = authentications.findById("pi_e2e_3ds").orElseThrow();
        assertThat(row.getThreeDSecureResult()).isEqualTo("authenticated");
        assertThat(row.getAuthenticationFlow()).isEqualTo("challenge");
        assertThat(row.isLiabilityShifted()).isTrue();
    }

    private boolean atRisk(String ref) {
        ResponseEntity<?> answer = state.byRef(ref, "Bearer " + CONSOLE);
        assertThat(answer.getStatusCode().value()).isEqualTo(200);
        return ((PurchaseStateController.PurchaseState) answer.getBody()).at_risk();
    }

    private WebhookResult deliver(String json) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType("application/json");
        request.addHeader("Stripe-Signature", "t=123,v1=test");
        request.setContent(json.getBytes(StandardCharsets.UTF_8));
        StripeWebhookPayload payload = handler.parsePayload(request);
        handler.validateSignature(payload, request);
        return handler.handle(payload);
    }

    private static String efw(String eventId, String paymentIntent) {
        return """
                {"id":"%s","type":"radar.early_fraud_warning.created","created":1733300000,"livemode":false,
                 "account":"%s","data":{"object":{"id":"issfr_%s","object":"radar.early_fraud_warning",
                   "actionable":true,"charge":"ch_%s","payment_intent":"%s","fraud_type":"made_with_stolen_card"}}}
                """.formatted(eventId, ACCOUNT, eventId, paymentIntent, paymentIntent);
    }

    private static StripePurchase purchase(String pi, StripePurchase.Status status, String voucherId) {
        Instant now = Instant.now();
        StripePurchase row = new StripePurchase();
        row.setEventId("evt_paid_" + pi);
        row.setCheckoutSessionId("cs_" + pi);
        row.setPaymentIntentId(pi);
        row.setConnectedAccountId(ACCOUNT);
        row.setAmountMinor(2500L);
        row.setCurrency("gbp");
        row.setStatus(status);
        row.setVoucherId(voucherId);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        return row;
    }
}
