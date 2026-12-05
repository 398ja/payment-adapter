package xyz.tcheeric.payment.adapter.stripe.webhook;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import xyz.tcheeric.payment.adapter.core.client.PaymentClient;
import xyz.tcheeric.payment.adapter.core.client.QuoteClient;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripeChargeAuthentication;
import xyz.tcheeric.payment.adapter.core.model.repository.ProcessedStripeWebhookEventRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripeChargeAuthenticationRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePaymentReferenceRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.service.StripeWebhookSignatureVerifier;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener;
import xyz.tcheeric.payment.adapter.webhook.exception.WebhookProcessingException;
import xyz.tcheeric.payment.adapter.webhook.spi.WebhookResult;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * payment-adapter#351 and #352, through the handler from raw Stripe JSON: an early fraud warning on
 * a stall's purchase reaches the listener, and a charge's 3D Secure outcome is stored by PaymentIntent.
 * Neither ever touches the mint path's payment reference.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StripeFraudSignalsWebhookTest {

    private static final String ACCOUNT = "acct_1MerchantXyz";

    @Mock private ProcessedStripeWebhookEventRepository processedEventRepository;
    @Mock private StripePaymentReferenceRepository paymentReferenceRepository;
    @Mock private QuoteClient quoteClient;
    @Mock private PaymentClient paymentClient;
    @Mock private StripeWebhookSignatureVerifier signatureVerifier;
    @Mock private StripePurchaseListener purchaseListener;
    @Mock private StripeChargeAuthenticationRepository chargeAuthentications;

    private StripeWebhookHandler handler;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        handler = new StripeWebhookHandler(processedEventRepository, paymentReferenceRepository,
                quoteClient, paymentClient, signatureVerifier);
        registry = new SimpleMeterRegistry();
        handler.setMeterRegistry(registry);
        when(processedEventRepository.findById(any())).thenReturn(Optional.empty());
        when(processedEventRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        when(chargeAuthentications.findById(any())).thenReturn(Optional.empty());
        when(chargeAuthentications.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    static String earlyFraudWarning(String account, boolean actionable) {
        String accountField = account == null ? "" : "\"account\":\"" + account + "\",";
        return """
                {"id":"evt_efw_1","type":"radar.early_fraud_warning.created","created":1733300000,"livemode":false,%s
                 "data":{"object":{"id":"issfr_1","object":"radar.early_fraud_warning","actionable":%s,
                   "charge":"ch_purchase","payment_intent":"pi_purchase","fraud_type":"made_with_stolen_card",
                   "created":1733300000,"livemode":false}}}
                """.formatted(accountField, actionable);
    }

    static String chargeSucceeded(String account, String threeDSecure) {
        String accountField = account == null ? "" : "\"account\":\"" + account + "\",";
        String tds = threeDSecure == null ? "null"
                : "{\"authentication_flow\":\"frictionless\",\"result\":\"" + threeDSecure
                        + "\",\"result_reason\":null,\"version\":\"2.2.0\"}";
        return """
                {"id":"evt_ch_1","type":"charge.succeeded","created":1733300000,"livemode":false,%s
                 "data":{"object":{"id":"ch_purchase","object":"charge","amount":2500,"currency":"gbp",
                   "payment_intent":"pi_purchase","status":"succeeded",
                   "payment_method_details":{"type":"card","card":{"brand":"visa","last4":"3184",
                     "three_d_secure":%s}}}}}
                """.formatted(accountField, tds);
    }

    private StripeWebhookPayload parse(String json) throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getInputStream()).thenReturn(stream(json));
        return handler.parsePayload(request);
    }

    private double counted(String status) {
        var counter = registry.find("imani.payments").tag("source", "card").tag("status", status).counters();
        return counter.stream().mapToDouble(c -> c.count()).sum();
    }

    // The EFW object is not a charge: its charge and payment intent are fields, both read for the listener.
    @Test
    void parsesAnEarlyFraudWarning() throws Exception {
        StripeWebhookPayload payload = parse(earlyFraudWarning(ACCOUNT, true));

        assertEquals("radar.early_fraud_warning.created", payload.getEventType());
        assertEquals("pi_purchase", payload.getPaymentIntentId());
        assertEquals("ch_purchase", payload.getChargeId());
        assertEquals("made_with_stolen_card", payload.getFraudType());
        assertTrue(payload.isFraudActionable());
        assertEquals(ACCOUNT, payload.getConnectedAccountId());
    }

    // A stall's warning reaches the listener with everything it needs, and is counted once.
    @Test
    void aWarningOnAPurchaseReachesTheListener() throws Exception {
        handler.setPurchaseListener(purchaseListener);

        WebhookResult result = handler.handle(parse(earlyFraudWarning(ACCOUNT, true)));

        ArgumentCaptor<StripePurchaseListener.FraudWarning> captor =
                ArgumentCaptor.forClass(StripePurchaseListener.FraudWarning.class);
        verify(purchaseListener).onPurchaseFraudWarning(captor.capture());
        assertEquals("pi_purchase", captor.getValue().paymentIntentId());
        assertEquals("made_with_stolen_card", captor.getValue().fraudType());
        assertTrue(captor.getValue().actionable());
        assertTrue(result.processed());
        assertEquals(1.0, counted("fraud_warning"));
        verifyNoInteractions(paymentReferenceRepository, quoteClient, paymentClient);
    }

    // actionable=false is passed through, so the listener records without parking.
    @Test
    void passesNonActionableThrough() throws Exception {
        handler.setPurchaseListener(purchaseListener);

        handler.handle(parse(earlyFraudWarning(ACCOUNT, false)));

        ArgumentCaptor<StripePurchaseListener.FraudWarning> captor =
                ArgumentCaptor.forClass(StripePurchaseListener.FraudWarning.class);
        verify(purchaseListener).onPurchaseFraudWarning(captor.capture());
        assertFalse(captor.getValue().actionable());
    }

    // A warning on a platform charge (a mint quote) has no voucher to hold: counted and acknowledged.
    @Test
    void aWarningOnAPlatformChargeIsAcknowledged() throws Exception {
        handler.setPurchaseListener(purchaseListener);

        WebhookResult result = handler.handle(parse(earlyFraudWarning(null, true)));

        assertTrue(result.processed());
        verify(purchaseListener, never()).onPurchaseFraudWarning(any());
        verifyNoInteractions(paymentReferenceRepository);
    }

    // Not recorded means not processed: Stripe must redeliver, or the voucher could be minted unchecked.
    @Test
    void isRefusedSoStripeRetriesWhenRecordingFails() throws Exception {
        handler.setPurchaseListener(purchaseListener);
        doThrow(new IllegalStateException("db down")).when(purchaseListener).onPurchaseFraudWarning(any());

        assertThrows(WebhookProcessingException.class, () -> handler.handle(parse(earlyFraudWarning(ACCOUNT, true))));
    }

    // Nothing listening: acknowledged, because a retry would find nothing listening either.
    @Test
    void isAcknowledgedWithNoListener() throws Exception {
        assertTrue(handler.handle(parse(earlyFraudWarning(ACCOUNT, true))).processed());
    }

    // The 3DS outcome is stored by PaymentIntent, from the charge's card details.
    @Test
    void storesTheThreeDSecureResultOfAPurchaseCharge() throws Exception {
        handler.setChargeAuthenticationRepository(chargeAuthentications);

        WebhookResult result = handler.handle(parse(chargeSucceeded(ACCOUNT, "authenticated")));

        ArgumentCaptor<StripeChargeAuthentication> captor = ArgumentCaptor.forClass(StripeChargeAuthentication.class);
        verify(chargeAuthentications).save(captor.capture());
        StripeChargeAuthentication saved = captor.getValue();
        assertEquals("pi_purchase", saved.getPaymentIntentId());
        assertEquals("ch_purchase", saved.getChargeId());
        assertEquals(ACCOUNT, saved.getConnectedAccountId());
        assertEquals("authenticated", saved.getThreeDSecureResult());
        assertEquals("2.2.0", saved.getThreeDSecureVersion());
        assertEquals("frictionless", saved.getAuthenticationFlow());
        assertTrue(saved.isLiabilityShifted());
        // #353: which card paid, for the evidence pack.
        assertEquals("visa", saved.getCardBrand());
        assertEquals("3184", saved.getCardLast4());
        assertTrue(result.processed());
        assertEquals(1.0, registry.find("imani.payment.card.authentication").tag("result", "authenticated")
                .counter().count());
    }

    // No 3DS at all is stored as such (null), so the evidence pack can say "not protected".
    @Test
    void storesNoThreeDSecureAsNull() throws Exception {
        handler.setChargeAuthenticationRepository(chargeAuthentications);

        handler.handle(parse(chargeSucceeded(ACCOUNT, null)));

        ArgumentCaptor<StripeChargeAuthentication> captor = ArgumentCaptor.forClass(StripeChargeAuthentication.class);
        verify(chargeAuthentications).save(captor.capture());
        assertNull(captor.getValue().getThreeDSecureResult());
        assertFalse(captor.getValue().isLiabilityShifted());
        assertEquals(1.0, registry.find("imani.payment.card.authentication").tag("result", "none")
                .counter().count());
    }

    // A platform charge is counted, not stored: no stall carries its disputes.
    @Test
    void aPlatformChargeIsCountedNotStored() throws Exception {
        handler.setChargeAuthenticationRepository(chargeAuthentications);

        handler.handle(parse(chargeSucceeded(null, "exempted")));

        verify(chargeAuthentications, never()).save(any());
        assertEquals(1.0, registry.find("imani.payment.card.authentication").tag("result", "exempted")
                .counter().count());
        verifyNoInteractions(paymentReferenceRepository, quoteClient, paymentClient);
    }

    // A failed write is refused so Stripe redelivers, rather than losing the stall's liability record.
    @Test
    void aFailedWriteIsRefused() throws Exception {
        handler.setChargeAuthenticationRepository(chargeAuthentications);
        when(chargeAuthentications.save(any())).thenThrow(new IllegalStateException("db down"));

        assertThrows(WebhookProcessingException.class,
                () -> handler.handle(parse(chargeSucceeded(ACCOUNT, "authenticated"))));
    }

    // #353: a dispute's id, reason and evidence deadline reach the listener from the dispute object.
    @Test
    void aDisputeCarriesItsReasonAndDeadline() throws Exception {
        handler.setPurchaseListener(purchaseListener);
        StripeWebhookPayload payload = parse("""
                {"id":"evt_dp_1","type":"charge.dispute.created","created":1733300000,"livemode":false,
                 "account":"%s","data":{"object":{"id":"dp_1Abc","object":"dispute","amount":2500,"currency":"gbp",
                   "charge":"ch_purchase","payment_intent":"pi_purchase","reason":"fraudulent","status":"needs_response",
                   "evidence_details":{"due_by":1734047999,"has_evidence":false,"submission_count":0}}}}
                """.formatted(ACCOUNT));

        assertEquals("dp_1Abc", payload.getDisputeId());
        assertEquals("ch_purchase", payload.getChargeId());
        handler.handle(payload);

        ArgumentCaptor<StripePurchaseListener.ReversedPurchase> captor =
                ArgumentCaptor.forClass(StripePurchaseListener.ReversedPurchase.class);
        verify(purchaseListener).onPurchaseReversed(captor.capture());
        StripePurchaseListener.ReversedPurchase r = captor.getValue();
        assertTrue(r.disputed());
        assertEquals("dp_1Abc", r.disputeId());
        assertEquals("fraudulent", r.disputeReason());
        assertEquals(java.time.Instant.ofEpochSecond(1734047999L), r.evidenceDueBy());
    }

    // A charge or a refund never carries dispute details, even though its object has an id.
    @Test
    void aChargeCarriesNoDisputeDetails() throws Exception {
        StripeWebhookPayload payload = parse(chargeSucceeded(ACCOUNT, "authenticated"));
        assertNull(payload.getDisputeId());
        assertNull(payload.getDisputeEvidenceDueBy());
    }

    // Both new types are handled events, so the subscription check asks Stripe for them.
    @Test
    void bothEventsAreInTheSubscriptionList() {
        assertTrue(StripePaymentEvent.types().contains("charge.succeeded"));
        assertTrue(StripePaymentEvent.types().contains("radar.early_fraud_warning.created"));
    }

    private static ServletInputStream stream(String content) {
        ByteArrayInputStream bytes = new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
        return new ServletInputStream() {
            @Override
            public int read() {
                return bytes.read();
            }

            @Override
            public boolean isFinished() {
                return bytes.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
            }
        };
    }
}
