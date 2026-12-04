package xyz.tcheeric.payment.adapter.test.e2e.flow;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletRequest;
import xyz.tcheeric.payment.adapter.core.client.PaymentClient;
import xyz.tcheeric.payment.adapter.core.client.QuoteClient;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.ConnectedStripeAccount;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripeChargeAuthenticationRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.connect.DisputeEvidenceService;
import xyz.tcheeric.payment.adapter.stripe.connect.model.DisputeEvidencePack;
import xyz.tcheeric.payment.adapter.stripe.webhook.StripeWebhookHandler;
import xyz.tcheeric.payment.adapter.stripe.webhook.StripeWebhookPayload;
import xyz.tcheeric.payment.adapter.stripe.webhook.purchase.RecordingPurchaseListener;
import xyz.tcheeric.payment.adapter.test.e2e.BaseE2ETest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * payment-adapter#353 end to end on Postgres: Stripe's own charge.succeeded and charge.dispute.created
 * JSON through the real handler and listener, then the stall's evidence pack read from what they stored.
 */
class StripeDisputeEvidenceE2ETest extends BaseE2ETest {

    private static final String ACCOUNT = "acct_1E2eDispute";
    private static final String STALL = "f".repeat(64);
    private static final String PI = "pi_e2e_dispute";
    private static final long DUE = 1767225599L; // 2025-12-31T23:59:59Z

    @Autowired private StripePurchaseRepository purchases;
    @Autowired private ConnectedStripeAccountRepository accounts;
    @Autowired private StripeChargeAuthenticationRepository authentications;

    private StripeWebhookHandler handler;

    @BeforeEach
    void setUp() {
        cleanDatabase();
        purchases.deleteAll();
        authentications.deleteAll();
        accounts.findByMerchantPubkey(STALL).ifPresent(accounts::delete);
        handler = new StripeWebhookHandler(processedStripeWebhookEventRepository, stripePaymentReferenceRepository,
                new QuoteClient(), new PaymentClient(), (raw, sig) -> {
                });
        handler.setPurchaseListener(new RecordingPurchaseListener(purchases, accounts));
        handler.setChargeAuthenticationRepository(authentications);
    }

    @Test
    void aFraudDisputeProducesAPackLedByThreeDSecure() {
        ConnectedStripeAccount account = new ConnectedStripeAccount();
        account.setMerchantPubkey(STALL);
        account.setStripeAccountId(ACCOUNT);
        account.setCreatedAt(Instant.now());
        account.setUpdatedAt(Instant.now());
        accounts.save(account);
        purchases.save(purchase());

        deliver("""
                {"id":"evt_e2e_dp_ch","type":"charge.succeeded","created":1733300000,"livemode":false,"account":"%s",
                 "data":{"object":{"id":"ch_e2e_dp","object":"charge","amount":2500,"currency":"gbp",
                   "payment_intent":"%s","status":"succeeded",
                   "payment_method_details":{"type":"card","card":{"brand":"visa","last4":"0259","three_d_secure":
                     {"authentication_flow":"challenge","result":"authenticated","version":"2.2.0"}}}}}}
                """.formatted(ACCOUNT, PI));
        deliver("""
                {"id":"evt_e2e_dp","type":"charge.dispute.created","created":1733400000,"livemode":false,"account":"%s",
                 "data":{"object":{"id":"dp_e2e","object":"dispute","amount":2500,"currency":"gbp",
                   "charge":"ch_e2e_dp","payment_intent":"%s","reason":"fraudulent","status":"needs_response",
                   "evidence_details":{"due_by":%d,"has_evidence":false}}}}
                """.formatted(ACCOUNT, PI, DUE));

        StripePurchase row = purchases.findByPaymentIntentId(PI).orElseThrow();
        assertThat(row.isDisputed()).isTrue();
        assertThat(row.getDisputeReason()).isEqualTo("fraudulent");
        assertThat(row.getDisputeEvidenceDueBy()).isEqualTo(Instant.ofEpochSecond(DUE));

        DisputeEvidencePack pack = new DisputeEvidenceService(accounts, purchases, authentications,
                Clock.systemUTC()).prepare(STALL, PI).orElseThrow();
        assertThat(pack.disputeId()).isEqualTo("dp_e2e");
        assertThat(pack.disputeStatus()).isEqualTo("open");
        assertThat(pack.sections().get(0).stripeField()).isEqualTo("uncategorized_text");
        assertThat(pack.sections().get(0).text()).contains("visa ending 0259", "3D Secure 2.2.0 (challenge)");
        assertThat(pack.plainText()).contains("Respond in your Stripe dashboard by 31 Dec 2025, 23:59 UTC");
    }

    private void deliver(String json) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType("application/json");
        request.addHeader("Stripe-Signature", "t=123,v1=test");
        request.setContent(json.getBytes(StandardCharsets.UTF_8));
        StripeWebhookPayload payload = handler.parsePayload(request);
        handler.validateSignature(payload, request);
        assertThat(handler.handle(payload).processed()).isTrue();
    }

    private static StripePurchase purchase() {
        Instant now = Instant.now();
        StripePurchase row = new StripePurchase();
        row.setEventId("evt_paid_e2e_dp");
        row.setCheckoutSessionId("cs_e2e_dp");
        row.setPaymentIntentId(PI);
        row.setConnectedAccountId(ACCOUNT);
        row.setAmountMinor(2500L);
        row.setCurrency("gbp");
        row.setStatus(StripePurchase.Status.DISCHARGED);
        row.setVoucherId("voucher-e2e-dp");
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        return row;
    }
}
