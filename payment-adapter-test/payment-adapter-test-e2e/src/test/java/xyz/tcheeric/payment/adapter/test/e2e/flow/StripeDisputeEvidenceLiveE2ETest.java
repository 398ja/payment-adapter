package xyz.tcheeric.payment.adapter.test.e2e.flow;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.stripe.StripeClient;
import com.stripe.model.Dispute;
import com.google.gson.JsonParser;
import com.stripe.net.ApiResource;
import com.stripe.net.RawRequestOptions;
import com.stripe.model.PaymentIntent;
import com.stripe.net.RequestOptions;
import com.stripe.param.DisputeListParams;
import com.stripe.param.PaymentIntentCreateParams;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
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
import xyz.tcheeric.payment.adapter.stripe.connect.StripeSdkConnectClient;
import xyz.tcheeric.payment.adapter.stripe.connect.model.DisputeEvidencePack;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;
import xyz.tcheeric.payment.adapter.stripe.webhook.StripeWebhookHandler;
import xyz.tcheeric.payment.adapter.stripe.webhook.StripeWebhookPayload;
import xyz.tcheeric.payment.adapter.stripe.webhook.purchase.RecordingPurchaseListener;
import xyz.tcheeric.payment.adapter.test.e2e.BaseE2ETest;

/**
 * payment-adapter#353 against Stripe's real TEST mode, end to end on Postgres: a payment with the dispute
 * test card on a connected Standard account, Stripe's own {@code charge.succeeded} and
 * {@code charge.dispute.created} events (fetched from Stripe, not written by hand) through the real handler,
 * the stall's pack from what was stored, then prefill staging it on the real dispute without submitting.
 *
 * <p>Opt-in, test keys only: {@code STRIPE_TEST_SECRET_KEY} and {@code STRIPE_TEST_CONNECTED_ACCOUNT} (a
 * connected account with charges enabled). Creates one £15 test payment per run.
 */
@EnabledIfEnvironmentVariable(named = "STRIPE_TEST_SECRET_KEY", matches = "(sk|rk)_test_.+")
@EnabledIfEnvironmentVariable(named = "STRIPE_TEST_CONNECTED_ACCOUNT", matches = "acct_.+")
class StripeDisputeEvidenceLiveE2ETest extends BaseE2ETest {

    private static final String STALL = "e".repeat(64);

    @Autowired private StripePurchaseRepository purchases;
    @Autowired private ConnectedStripeAccountRepository accounts;
    @Autowired private StripeChargeAuthenticationRepository authentications;

    private final String key = System.getenv("STRIPE_TEST_SECRET_KEY");
    private final String account = System.getenv("STRIPE_TEST_CONNECTED_ACCOUNT");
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
    void aRealTestModeDisputeIsPackedAndStagedOnStripe() throws Exception {
        StripeClient stripe = new StripeClient(key);
        RequestOptions onAccount = RequestOptions.builder().setStripeAccount(account).build();

        PaymentIntent pi = stripe.paymentIntents().create(PaymentIntentCreateParams.builder()
                .setAmount(1500L).setCurrency("gbp").setPaymentMethod("pm_card_createDispute").setConfirm(true)
                .addPaymentMethodType("card").putMetadata("imani_test", "353-live-e2e").build(), onAccount);
        assertThat(pi.getStatus()).isEqualTo("succeeded");

        ConnectedStripeAccount connected = new ConnectedStripeAccount();
        connected.setMerchantPubkey(STALL);
        connected.setStripeAccountId(account);
        connected.setCreatedAt(Instant.now());
        connected.setUpdatedAt(Instant.now());
        accounts.save(connected);
        purchases.save(purchase(pi.getId()));

        Dispute dispute = awaitDispute(stripe, pi.getId(), onAccount);
        deliver(awaitEvent(stripe, "charge.succeeded", pi.getLatestCharge(), onAccount));
        deliver(awaitEvent(stripe, "charge.dispute.created", dispute.getId(), onAccount));

        StripePurchase row = purchases.findByPaymentIntentId(pi.getId()).orElseThrow();
        assertThat(row.isDisputed()).isTrue();
        assertThat(row.getDisputeId()).isEqualTo(dispute.getId());
        assertThat(row.getDisputeReason()).isEqualTo(dispute.getReason());
        assertThat(row.getDisputeEvidenceDueBy())
                .isEqualTo(Instant.ofEpochSecond(dispute.getEvidenceDetails().getDueBy()));

        StripeGatewayProperties properties = new StripeGatewayProperties();
        properties.setSecretKey(key);
        DisputeEvidenceService service = new DisputeEvidenceService(accounts, purchases, authentications,
                Clock.systemUTC(), new StripeSdkConnectClient(properties));

        DisputeEvidencePack pack = service.prepare(STALL, pi.getId()).orElseThrow();
        assertThat(pack.disputeStatus()).isEqualTo("open");
        assertThat(pack.plainText()).contains(pi.getId(), "0259");

        var first = service.prefill(STALL, pi.getId()).orElseThrow();
        assertThat(first.disputeId()).isEqualTo(dispute.getId());
        assertThat(first.filled()).contains("uncategorized_text");
        var second = service.prefill(STALL, pi.getId()).orElseThrow();
        assertThat(second.filled()).isEmpty();

        Dispute staged = stripe.disputes().retrieve(dispute.getId(), onAccount);
        assertThat(staged.getStatus()).isEqualTo("needs_response");
        assertThat(staged.getEvidenceDetails().getSubmissionCount()).isZero();
        assertThat(staged.getEvidence().getUncategorizedText()).contains(pi.getId());

        // Another stall never sees it.
        assertThat(service.prepare("d".repeat(64), pi.getId())).isEmpty();
    }

    private static Dispute awaitDispute(StripeClient stripe, String pi, RequestOptions on) throws Exception {
        for (int i = 0; i < 30; i++) {
            List<Dispute> found = stripe.disputes().list(DisputeListParams.builder().setPaymentIntent(pi).build(), on)
                    .getData();
            if (!found.isEmpty()) {
                return found.get(0);
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("no dispute for " + pi);
    }

    /** Stripe's own event for {@code objectId}, as Stripe serialised it, with the connected account set. */
    private static String awaitEvent(StripeClient stripe, String type, String objectId, RequestOptions on)
            throws Exception {
        RawRequestOptions raw = RawRequestOptions.builder().setStripeAccount(on.getStripeAccount()).build();
        for (int i = 0; i < 30; i++) {
            String body = stripe.rawRequest(ApiResource.RequestMethod.GET, "/v1/events?limit=20&type=" + type, null, raw)
                    .body();
            Optional<JsonObject> event = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("data")
                    .asList().stream().map(e -> e.getAsJsonObject())
                    .filter(e -> objectId.equals(e.getAsJsonObject("data").getAsJsonObject("object")
                            .get("id").getAsString()))
                    .findFirst();
            if (event.isPresent()) {
                JsonObject json = event.get();
                json.addProperty("account", on.getStripeAccount());
                return json.toString();
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("no " + type + " for " + objectId);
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

    private StripePurchase purchase(String pi) {
        Instant now = Instant.now();
        StripePurchase row = new StripePurchase();
        row.setEventId("evt_paid_" + pi);
        row.setCheckoutSessionId("cs_" + pi);
        row.setPaymentIntentId(pi);
        row.setConnectedAccountId(account);
        row.setAmountMinor(1500L);
        row.setCurrency("gbp");
        row.setStatus(StripePurchase.Status.DISCHARGED);
        row.setVoucherId("voucher-" + pi);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        return row;
    }
}
