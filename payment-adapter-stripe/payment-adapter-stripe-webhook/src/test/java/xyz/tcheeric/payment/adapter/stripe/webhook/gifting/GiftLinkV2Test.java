package xyz.tcheeric.payment.adapter.stripe.webhook.gifting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import xyz.tcheeric.payment.adapter.core.model.entity.gifting.PurchaseDraft;

/**
 * Custody phase 3, item 14 (T9): the email-gift link secret never reaches Imani.
 *
 * <ul>
 *   <li>The draft carries the link's PUBLIC key {@code linkPubkey} (and the mail half {@code mailHalf},
 *       which alone is not a key) in place of the sealed secret.</li>
 *   <li>{@code pay} takes {@code refundProof}, a Schnorr signature by R over
 *       {@code "imani-gift-refund|" + draftId + "|" + refundPubkey}, in place of the return link, and
 *       the buyer's email becomes a notice with no secret.</li>
 *   <li>{@code GIFTING_RETURN_LINK_FORWARD} (off, log, refuse) retires the return link.</li>
 * </ul>
 */
class GiftLinkV2Test extends GiftingServiceTest {

    static final String OTHER_SECRET = "2b".repeat(32);
    static final String L = pubkeyOf("3c".repeat(32));
    static final String M = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE";

    GiftingService.DraftRequest v2(String email, String linkPubkey, String mailHalf) {
        return new GiftingService.DraftRequest(STALL, "alice@imani.casa", 2000L, "EUR", "EUR:90:1",
                new GiftingService.Delivery("email", null, email, R, null, linkPubkey, mailHalf), null, null, "me@example.com");
    }

    static String proof(String secretHex, UUID draftId, String refundPubkey) {
        try {
            byte[] msg = MessageDigest.getInstance("SHA-256")
                    .digest(("imani-gift-refund|" + draftId + "|" + refundPubkey).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(nostr.crypto.schnorr.Schnorr.sign(msg, HexFormat.of().parseHex(secretHex), new byte[32]));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ─── the draft ───────────────────────────────────────────────────────────

    @Test
    void aV2EmailDraftKeepsTheLinkPublicKeyAndMailHalfAndNoSeal() {
        UUID id = created(service.create(v2("bob@example.com", L, M), null));
        PurchaseDraft d = store.get(id);
        assertEquals(L, d.getLinkPubkey());
        assertEquals(M, d.getMailHalf());
        assertNull(d.getSealedSecret());
        // The page never gets the mail half back.
        assertFalse(String.valueOf(service.get(id).body()).contains(M));
    }

    @Test
    void aV2DraftWithNoMailHalfIsTheBuyerSendingItThemself() {
        UUID id = created(service.create(v2("bob@example.com", L, null), null));
        assertEquals(L, store.get(id).getLinkPubkey());
        assertNull(store.get(id).getMailHalf());
    }

    @Test
    void aMalformedOrReusedLinkKeyIsRefused() {
        for (String bad : java.util.List.of("abc", L.toUpperCase(), "g".repeat(64), R)) {
            assertEquals(HttpStatus.BAD_REQUEST, service.create(v2("bob@example.com", bad, M), null).status(), bad);
        }
        assertEquals(HttpStatus.BAD_REQUEST, service.create(v2("bob@example.com", L, "not-a-half"), null).status());
        assertTrue(store.isEmpty());
    }

    @Test
    void anEmailDraftNeedsExactlyOneOfSealOrLinkKey() {
        assertEquals(HttpStatus.BAD_REQUEST, service.create(v2("bob@example.com", null, null), null).status());
        var both = new GiftingService.DraftRequest(STALL, "alice@imani.casa", 2000L, "EUR", "EUR:90:1",
                new GiftingService.Delivery("email", null, "bob@example.com", R, "v1.abc.def", L, M), null, null, "me@example.com");
        assertEquals(HttpStatus.BAD_REQUEST, service.create(both, null).status());
        assertTrue(store.isEmpty());
    }

    // ─── the refund proof ────────────────────────────────────────────────────

    @Test
    void aValidRefundProofPaysAndTheBuyerGetsANoticeWithNoSecret() {
        UUID id = created(service.create(v2("bob@example.com", L, M), null));
        String p = proof(SECRET, id, R);
        assertEquals(HttpStatus.OK, service.pay(id, null, p).status());
        assertEquals(1, mails.size());
        Sent sent = mails.get(0);
        assertEquals(ReturnLinkMailer.NOTICE_TEMPLATE, sent.template());
        assertEquals("me@example.com", sent.to());
        assertFalse(sent.fields().containsKey("returnUrl"));
        assertFalse(String.valueOf(sent.fields()).contains(SECRET));
        assertFalse(String.valueOf(store.get(id)).contains(p));
    }

    @Test
    void aCodeGiftWithAProofGetsTheCodeNotice() {
        UUID id = created(service.create(code("bob@example.com"), null));
        assertEquals(HttpStatus.OK, service.pay(id, null, proof(SECRET, id, R)).status());
        assertEquals(ReturnLinkMailer.CODE_NOTICE_TEMPLATE, mails.get(0).template());
        assertFalse(mails.get(0).fields().containsKey("returnUrl"));
    }

    @Test
    void aProofByAnotherKeyIsRefused() {
        UUID id = created(service.create(v2("bob@example.com", L, M), null));
        var a = service.pay(id, null, proof(OTHER_SECRET, id, R));
        assertEquals(HttpStatus.BAD_REQUEST, a.status());
        assertEquals(GiftingService.REFUND_PROOF_INVALID, error(a));
        assertNoCheckoutOrMail();
    }

    @Test
    void aProofOverAnotherDraftOrReplayedOnASecondDraftIsRefused() {
        UUID first = created(service.create(v2("bob@example.com", L, M), null));
        UUID second = created(service.create(v2("carol@example.com", L, M), null));
        String forFirst = proof(SECRET, first, R);
        assertEquals(GiftingService.REFUND_PROOF_INVALID, error(service.pay(second, null, forFirst)));
        assertNoCheckoutOrMail();
        assertEquals(HttpStatus.OK, service.pay(first, null, forFirst).status());
    }

    @Test
    void aMalformedProofIsRefused() {
        UUID id = created(service.create(v2("bob@example.com", L, M), null));
        for (String bad : java.util.List.of("", "zz", "0".repeat(128), proof(SECRET, id, R).toUpperCase())) {
            assertEquals(HttpStatus.BAD_REQUEST, service.pay(id, null, bad).status(), bad);
        }
        assertNoCheckoutOrMail();
    }

    // ─── GIFTING_RETURN_LINK_FORWARD ─────────────────────────────────────────

    @Test
    void offAndLogStillForwardTheReturnLink() {
        for (GiftingService.ReturnLinkForward mode : java.util.List.of(GiftingService.ReturnLinkForward.OFF, GiftingService.ReturnLinkForward.LOG)) {
            mails.clear();
            service.withReturnLinkForward(mode);
            UUID id = created(service.create(handle("bob@example.com"), null));
            assertEquals(HttpStatus.OK, service.pay(id, LINK, null).status(), mode.name());
            assertEquals(ReturnLinkMailer.TEMPLATE, mails.get(0).template());
        }
    }

    @Test
    void refuseRefusesTheReturnLinkButNotAProof() {
        service.withReturnLinkForward(GiftingService.ReturnLinkForward.REFUSE);
        UUID id = created(service.create(handle("bob@example.com"), null));
        var a = service.pay(id, LINK, null);
        assertEquals(HttpStatus.BAD_REQUEST, a.status());
        assertEquals(GiftingService.RETURN_LINK_RETIRED, error(a));
        assertNoCheckoutOrMail();
        assertEquals(HttpStatus.OK, service.pay(id, null, proof(SECRET, id, R)).status());
    }

    @Test
    void theModeParsesAndDefaultsOff() {
        assertEquals(GiftingService.ReturnLinkForward.OFF, GiftingService.ReturnLinkForward.parse(null));
        assertEquals(GiftingService.ReturnLinkForward.OFF, GiftingService.ReturnLinkForward.parse(""));
        assertEquals(GiftingService.ReturnLinkForward.LOG, GiftingService.ReturnLinkForward.parse(" log "));
        assertEquals(GiftingService.ReturnLinkForward.REFUSE, GiftingService.ReturnLinkForward.parse("REFUSE"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> GiftingService.ReturnLinkForward.parse("enforce"));
    }

    @Test
    void theProofIsNeverEchoedInTheRequestLog() {
        assertFalse(new xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseCheckoutController.PurchaseRequest(
                null, null, null, UUID.randomUUID().toString(), null, "ab".repeat(64)).toString().contains("ab".repeat(64)));
    }

    private void assertNoCheckoutOrMail() {
        assertTrue(mails.isEmpty());
        verify(checkout, never()).createPurchaseSession(anyString(), anyInt(), anyString(), anyString(), anyString(), any(), any(), any(), any());
    }
}
