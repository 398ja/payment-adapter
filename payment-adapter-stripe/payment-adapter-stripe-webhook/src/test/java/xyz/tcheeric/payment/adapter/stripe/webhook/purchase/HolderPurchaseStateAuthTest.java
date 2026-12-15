package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseStateControllerTest.NOW;
import static xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseStateControllerTest.ORIGIN;
import static xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseStateControllerTest.OTHER_SK;
import static xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseStateControllerTest.nip98;
import static xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseStateControllerTest.purchase;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import nostr.crypto.schnorr.Schnorr;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.gifting.Nip98Verifier;

/**
 * payment-adapter#366: the holder read is signed by the purchase's recipient key, and an unsigned read
 * is answered only inside the time-boxed rollout window.
 */
class HolderPurchaseStateAuthTest {

    static final byte[] HOLDER_SK = HexFormat.of().parseHex("5a".repeat(32));
    static final String REF = "pi_3Abc";
    static final String URL = ORIGIN + PurchaseStateController.PREFIX + "/holder/" + REF;
    static final Instant INSIDE = Instant.ofEpochSecond(NOW);

    final StripePurchaseRepository purchases = mock(StripePurchaseRepository.class);
    String holder;

    @BeforeEach
    void setUp() throws Exception {
        holder = HexFormat.of().formatHex(Schnorr.genPubKey(HOLDER_SK));
        StripePurchase p = purchase(1000, 300L, false);
        p.setRecipientPubkey(holder);
        when(purchases.findByPaymentIntentId(REF)).thenReturn(Optional.of(p));
    }

    PurchaseStateController controller(Instant legacyUntil) {
        return new PurchaseStateController(purchases, new Nip98Verifier(Clock.fixed(INSIDE, ZoneOffset.UTC)),
                List.of(ORIGIN), new PurchaseStateController.Credentials("read", "console", "issuer", "operator"))
                .holderLegacyUntil(legacyUntil, Clock.fixed(INSIDE, ZoneOffset.UTC));
    }

    @Test
    void theRecipientKeyReadsItsVoucherState() throws Exception {
        ResponseEntity<?> r = controller(null).forHolder(REF, nip98(HOLDER_SK, URL, "GET", NOW), null);

        assertEquals(200, r.getStatusCode().value());
        assertEquals("PARTLY_REFUNDED", ((PurchaseStateController.HolderState) r.getBody()).status());
        assertNull(r.getHeaders().getFirst("Deprecation"), "a signed read is not deprecated");
    }

    @Test
    void anotherSignerReadsTheSame404AsAnUnknownRef() throws Exception {
        PurchaseStateController c = controller(null);
        when(purchases.findByPaymentIntentId("pi_nope")).thenReturn(Optional.empty());

        assertEquals(404, c.forHolder(REF, nip98(OTHER_SK, URL, "GET", NOW), null).getStatusCode().value());
        assertEquals(404, c.forHolder("pi_nope", nip98(OTHER_SK,
                ORIGIN + PurchaseStateController.PREFIX + "/holder/pi_nope", "GET", NOW), null).getStatusCode().value());
    }

    @Test
    void aPurchaseWithNoRecipientKeyIsNotReadableBySignature() throws Exception {
        StripePurchase claimLink = purchase(1000, null, false);
        when(purchases.findByPaymentIntentId(REF)).thenReturn(Optional.of(claimLink));

        assertEquals(404, controller(null).forHolder(REF, nip98(HOLDER_SK, URL, "GET", NOW), null)
                .getStatusCode().value());
    }

    @Test
    void aStaleWrongUrlOrWrongMethodSignatureIs401() throws Exception {
        PurchaseStateController c = controller(null);
        assertEquals(401, c.forHolder(REF, nip98(HOLDER_SK, URL, "GET", NOW - 600), null).getStatusCode().value());
        assertEquals(401, c.forHolder(REF, nip98(HOLDER_SK, URL.replace(REF, "pi_other"), "GET", NOW), null)
                .getStatusCode().value());
        assertEquals(401, c.forHolder(REF, nip98(HOLDER_SK, URL, "POST", NOW), null).getStatusCode().value());
        assertEquals(401, c.forHolder(REF, "Bearer read", null).getStatusCode().value());
    }

    @Test
    void unsignedIsAnsweredInsideTheWindowWithSunsetHeaders() {
        ResponseEntity<?> r = controller(INSIDE.plusSeconds(3600)).forHolder(REF, null, null);

        assertEquals(200, r.getStatusCode().value());
        assertEquals("true", r.getHeaders().getFirst("Deprecation"));
        assertNotNull(r.getHeaders().getFirst("Sunset"));
    }

    @Test
    void unsignedIs401OnceTheWindowCloses() {
        assertEquals(401, controller(INSIDE).forHolder(REF, null, null).getStatusCode().value(), "at the cutoff");
        assertEquals(401, controller(null).forHolder(REF, null, null).getStatusCode().value(), "window off");
        verify(purchases, never()).findByPaymentIntentId(any());
    }

    @Test
    void theSameSignedEventTwiceIsRefusedTheSecondTime() throws Exception {
        PurchaseStateController c = controller(null);
        String header = nip98(HOLDER_SK, URL, "GET", NOW);

        assertEquals(200, c.forHolder(REF, header, null).getStatusCode().value());
        assertEquals(401, c.forHolder(REF, header, null).getStatusCode().value(), "an exact replay");
        assertEquals(200, c.forHolder(REF, nip98(HOLDER_SK, URL, "GET", NOW - 1), null).getStatusCode().value(),
                "a fresh event from the same key");
    }

    @Test
    void aBadSignatureDoesNotBurnTheRealEventId() throws Exception {
        PurchaseStateController c = controller(null);
        assertEquals(401, c.forHolder(REF, nip98(HOLDER_SK, URL, "POST", NOW), null).getStatusCode().value());
        assertEquals(200, c.forHolder(REF, nip98(HOLDER_SK, URL, "GET", NOW), null).getStatusCode().value());
    }
}
