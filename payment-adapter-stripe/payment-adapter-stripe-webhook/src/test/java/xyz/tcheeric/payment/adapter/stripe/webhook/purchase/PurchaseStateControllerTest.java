package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** imani-wallet#277: the refund-state read, its two credentials, and the state mapping. */
class PurchaseStateControllerTest {

    static final ObjectMapper MAPPER = new ObjectMapper();
    static final long NOW = 1_800_000_000L;
    static final byte[] STALL_SK = HexFormat.of().parseHex("7f".repeat(32));
    static final byte[] OTHER_SK = HexFormat.of().parseHex("3c".repeat(32));
    static final String ORIGIN = "https://wallet.imani.casa";
    static final String READ = "read-only-token";
    static final String ISSUER = "issuer-token";
    static final String OPERATOR = "operator-token";
    static final String CONSOLE = "console-token";
    static final String PAYPAL_CAPTURE = "3C679366HH908993F";

    final StripePurchaseRepository purchases = mock(StripePurchaseRepository.class);
    PurchaseStateController controller;
    String stall;

    @BeforeEach
    void setUp() throws Exception {
        stall = HexFormat.of().formatHex(Schnorr.genPubKey(STALL_SK));
        controller = controller(READ);
    }

    PurchaseStateController controller(String readToken) {
        return controller(readToken, CONSOLE);
    }

    PurchaseStateController controller(String readToken, String consoleToken) {
        return new PurchaseStateController(purchases,
                new Nip98Verifier(Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC)),
                List.of(ORIGIN + "/"),
                new PurchaseStateController.Credentials(readToken, consoleToken, ISSUER, OPERATOR));
    }

    static String nip98(byte[] sk, String url, String method, long createdAt) throws Exception {
        String pubkey = HexFormat.of().formatHex(Schnorr.genPubKey(sk));
        ArrayNode tags = MAPPER.createArrayNode();
        tags.add(MAPPER.createArrayNode().add("u").add(url));
        tags.add(MAPPER.createArrayNode().add("method").add(method));
        ArrayNode canonical = MAPPER.createArrayNode().add(0).add(pubkey).add(createdAt).add(27235);
        canonical.add(tags);
        canonical.add("");
        byte[] id = MessageDigest.getInstance("SHA-256")
                .digest(MAPPER.writeValueAsString(canonical).getBytes(StandardCharsets.UTF_8));
        ObjectNode event = MAPPER.createObjectNode();
        event.put("id", HexFormat.of().formatHex(id));
        event.put("pubkey", pubkey);
        event.put("created_at", createdAt);
        event.put("kind", 27235);
        event.set("tags", tags);
        event.put("content", "");
        event.put("sig", HexFormat.of().formatHex(Schnorr.sign(id, sk, new byte[32])));
        return "Nostr " + Base64.getEncoder().encodeToString(MAPPER.writeValueAsBytes(event));
    }

    static StripePurchase purchase(long paid, Long refunded, boolean disputed) {
        StripePurchase p = new StripePurchase();
        p.setPaymentIntentId("pi_3Abc");
        p.setVoucherId("8027e345");
        p.setAmountMinor(paid);
        p.setCurrency("GBP");
        p.setRefundedAmountMinor(refunded);
        p.setDisputed(disputed);
        p.setStatus(StripePurchase.Status.DISCHARGED);
        p.setConnectedAccountId("acct_secret");
        p.setBuyerEmail("buyer@example.invalid");
        return p;
    }

    String stallUrl() {
        return ORIGIN + PurchaseStateController.PREFIX + "/stall/" + stall;
    }

    @Test
    @SuppressWarnings("unchecked")
    void aStallReadsItsOwnSalesWithNip98() throws Exception {
        when(purchases.findTop200ByStallPubkeyOrderByCreatedAtDesc(stall))
                .thenReturn(List.of(purchase(1000, 300L, false)));

        ResponseEntity<?> r = controller.byStall(stall, nip98(STALL_SK, stallUrl(), "GET", NOW));

        assertEquals(200, r.getStatusCode().value());
        PurchaseStateController.PurchaseState s = ((List<PurchaseStateController.PurchaseState>) r.getBody()).get(0);
        assertEquals("8027e345", s.voucher_id());
        assertEquals("pi_3Abc", s.ref());
        assertEquals(300L, s.refunded_amount_minor());
        assertEquals(700L, s.backed_minor());
        assertEquals("PARTLY_REFUNDED", s.status());
        assertEquals("gbp", s.currency());
        String json = MAPPER.findAndRegisterModules().writeValueAsString(s);
        assertFalse(json.contains("acct_") || json.contains("example.invalid"), json);
    }

    // #353: an open dispute tells the stall's wallet the reason and the deadline, for the in-app alert.
    @Test
    @SuppressWarnings("unchecked")
    void aStallSeesItsOpenDisputesDeadline() throws Exception {
        StripePurchase open = purchase(1000, null, true);
        open.setDisputeStatus(StripePurchase.DisputeStatus.OPEN);
        open.setDisputeReason("fraudulent");
        open.setDisputeEvidenceDueBy(Instant.ofEpochSecond(NOW + 86400));
        StripePurchase won = purchase(1000, null, false);
        won.setDisputeStatus(StripePurchase.DisputeStatus.WON);
        won.setDisputeReason("fraudulent");
        won.setDisputeEvidenceDueBy(Instant.ofEpochSecond(NOW - 86400));
        when(purchases.findTop200ByStallPubkeyOrderByCreatedAtDesc(stall)).thenReturn(List.of(open, won));

        List<PurchaseStateController.PurchaseState> s = (List<PurchaseStateController.PurchaseState>)
                controller.byStall(stall, nip98(STALL_SK, stallUrl(), "GET", NOW)).getBody();

        assertEquals("fraudulent", s.get(0).dispute_reason());
        assertEquals(Instant.ofEpochSecond(NOW + 86400), s.get(0).dispute_due_by());
        // A closed dispute has nothing left to answer: no alert.
        assertEquals(null, s.get(1).dispute_reason());
        assertEquals(null, s.get(1).dispute_due_by());
    }

    // #353: the holder never sees the dispute's reason or deadline.
    @Test
    void aHolderNeverSeesDisputeDetail() throws Exception {
        StripePurchase open = purchase(1000, null, true);
        open.setDisputeStatus(StripePurchase.DisputeStatus.OPEN);
        open.setDisputeReason("fraudulent");
        open.setDisputeEvidenceDueBy(Instant.ofEpochSecond(NOW + 86400));
        when(purchases.findByPaymentIntentId("pi_3Abc")).thenReturn(java.util.Optional.of(open));

        String json = MAPPER.findAndRegisterModules().writeValueAsString(controller.forHolder("pi_3Abc", null).getBody());

        assertFalse(json.contains("fraudulent") || json.contains("due_by"), json);
    }

    @Test
    void anotherKeyIsRefusedEvenWithAValidProof() throws Exception {
        ResponseEntity<?> r = controller.byStall(stall, nip98(OTHER_SK, stallUrl(), "GET", NOW));

        assertEquals(403, r.getStatusCode().value());
        verify(purchases, never()).findTop200ByStallPubkeyOrderByCreatedAtDesc(any());
    }

    @Test
    void noProofAStaleProofAnotherUrlOrTheIssuerTokenIs401() throws Exception {
        assertEquals(401, controller.byStall(stall, null).getStatusCode().value());
        assertEquals(401, controller.byStall(stall, "Bearer " + ISSUER).getStatusCode().value());
        assertEquals(401, controller.byStall(stall, nip98(STALL_SK, stallUrl(), "GET", NOW - 600))
                .getStatusCode().value());
        assertEquals(401, controller.byStall(stall, nip98(STALL_SK,
                "https://evil.example" + PurchaseStateController.PREFIX + "/stall/" + stall, "GET", NOW))
                .getStatusCode().value());
        assertEquals(401, controller.byStall(stall, nip98(STALL_SK, stallUrl(), "POST", NOW)).getStatusCode().value());
    }

    @Test
    void aMalformedStallIs400() {
        assertEquals(400, controller.byStall("nope", null).getStatusCode().value());
    }

    @Test
    void theGatewayReadsByRefWithItsOwnToken() {
        when(purchases.findByPaymentIntentId("pi_3Abc")).thenReturn(Optional.of(purchase(1000, 1000L, false)));

        ResponseEntity<?> r = controller.byRef("pi_3Abc", "Bearer " + READ);

        assertEquals(200, r.getStatusCode().value());
        PurchaseStateController.PurchaseState s = (PurchaseStateController.PurchaseState) r.getBody();
        assertEquals("REFUNDED", s.status());
        assertEquals(0L, s.backed_minor());
    }

    @Test
    void theIssuerTokenNeverReadsByRef() {
        assertEquals(401, controller.byRef("pi_3Abc", "Bearer " + ISSUER).getStatusCode().value());
        assertEquals(401, controller.byRef("pi_3Abc", null).getStatusCode().value());
    }

    @Test
    void anUnsetOrReusedReadTokenRefusesEverything() {
        assertEquals(503, controller(null, null).byRef("pi_3Abc", "Bearer x").getStatusCode().value());
        assertEquals(503, controller(ISSUER, null).byRef("pi_3Abc", "Bearer " + ISSUER).getStatusCode().value());
    }

    @Test
    void unknownRefIs404AndNonPiIs400() {
        when(purchases.findByPaymentIntentId(any())).thenReturn(Optional.empty());
        assertEquals(404, controller.byRef("pi_unknown", "Bearer " + READ).getStatusCode().value());
        assertEquals(400, controller.byRef("ch_123", "Bearer " + READ).getStatusCode().value());
    }

    @Test
    void stateMapping() {
        assertEquals("PAID", PurchaseStateController.PurchaseState.of(purchase(1000, null, false)).status());
        assertEquals(1000L, PurchaseStateController.PurchaseState.of(purchase(1000, null, false)).backed_minor());
        PurchaseStateController.PurchaseState over = PurchaseStateController.PurchaseState.of(purchase(1000, 1200L, false));
        assertEquals("REFUNDED", over.status());
        assertEquals(1000L, over.refunded_amount_minor());
        PurchaseStateController.PurchaseState disputed = PurchaseStateController.PurchaseState.of(purchase(1000, 300L, true));
        assertEquals("DISPUTED", disputed.status());
        assertEquals(0L, disputed.backed_minor());
    }

    @Test
    void aHolderReadsOnlyStatusAndAmountsByRef() throws Exception {
        when(purchases.findByPaymentIntentId("pi_3Abc")).thenReturn(Optional.of(purchase(1000, 300L, false)));

        ResponseEntity<?> r = controller.forHolder("pi_3Abc", null);

        assertEquals(200, r.getStatusCode().value());
        PurchaseStateController.HolderState s = (PurchaseStateController.HolderState) r.getBody();
        assertEquals("PARTLY_REFUNDED", s.status());
        assertEquals(700L, s.backed_minor());
        String json = MAPPER.findAndRegisterModules().writeValueAsString(s);
        assertFalse(json.contains("8027e345") || json.contains("acct_") || json.contains("example.invalid"), json);
    }

    @Test
    void aHolderGets404ForUnknownAndMalformedAlike() {
        when(purchases.findByPaymentIntentId(any())).thenReturn(Optional.empty());
        assertEquals(404, controller.forHolder("pi_nope", null).getStatusCode().value());
        assertEquals(404, controller.forHolder("ch_nope", null).getStatusCode().value());
    }

    @Test
    void theHolderReadIsRateLimited() {
        when(purchases.findByPaymentIntentId(any())).thenReturn(Optional.empty());
        int limited = 0;
        for (int i = 0; i < 40; i++) {
            if (controller.forHolder("pi_x", null).getStatusCode().value() == 429) {
                limited++;
            }
        }
        assertEquals(true, limited > 0);
    }

    @Test
    void eachForwardedClientHasItsOwnBucket() {
        // Behind the edge every request has nginx's remote address; X-Forwarded-For names the client.
        when(purchases.findByPaymentIntentId(any())).thenReturn(Optional.empty());
        org.springframework.mock.web.MockHttpServletRequest abuser = new org.springframework.mock.web.MockHttpServletRequest();
        abuser.setRemoteAddr("10.0.0.2");
        abuser.addHeader("X-Forwarded-For", "203.0.113.7, 10.0.0.2");
        org.springframework.mock.web.MockHttpServletRequest other = new org.springframework.mock.web.MockHttpServletRequest();
        other.setRemoteAddr("10.0.0.2");
        other.addHeader("X-Forwarded-For", "198.51.100.9");
        int limited = 0;
        for (int i = 0; i < 40; i++) {
            if (controller.forHolder("pi_x", abuser).getStatusCode().value() == 429) {
                limited++;
            }
        }
        assertEquals(true, limited > 0, "the abuser is limited");
        assertEquals(404, controller.forHolder("pi_x", other).getStatusCode().value(), "another client is not");
    }
    // The console's own token reads a purchase by its processor reference.
    @Test
    void theConsoleReadsByRefWithItsOwnToken() {
        when(purchases.findByPaymentIntentId("pi_3Abc")).thenReturn(Optional.of(purchase(1000, null, false)));

        ResponseEntity<?> r = controller.byRef("pi_3Abc", "Bearer " + CONSOLE);

        assertEquals(200, r.getStatusCode().value());
        assertEquals("8027e345", ((PurchaseStateController.PurchaseState) r.getBody()).voucher_id());
    }

    // The console's own token reads a purchase by the voucher it was issued as.
    @Test
    void theConsoleReadsByVoucherWithItsOwnToken() {
        when(purchases.findFirstByVoucherIdOrderByCreatedAtDesc("8027e345"))
                .thenReturn(Optional.of(purchase(1000, 300L, false)));

        ResponseEntity<?> r = controller.byVoucher("8027e345", "Bearer " + CONSOLE);

        assertEquals(200, r.getStatusCode().value());
        PurchaseStateController.PurchaseState s = (PurchaseStateController.PurchaseState) r.getBody();
        assertEquals("pi_3Abc", s.ref());
        assertEquals("PARTLY_REFUNDED", s.status());
    }

    // The gateway's read token, the issuer's and the operator's never read by voucher, nor does no token.
    @Test
    void onlyTheConsoleTokenReadsByVoucher() {
        assertEquals(401, controller.byVoucher("8027e345", "Bearer " + READ).getStatusCode().value());
        assertEquals(401, controller.byVoucher("8027e345", "Bearer " + ISSUER).getStatusCode().value());
        assertEquals(401, controller.byVoucher("8027e345", "Bearer " + OPERATOR).getStatusCode().value());
        assertEquals(401, controller.byVoucher("8027e345", "Bearer wrong").getStatusCode().value());
        assertEquals(401, controller.byVoucher("8027e345", CONSOLE).getStatusCode().value());
        assertEquals(401, controller.byVoucher("8027e345", null).getStatusCode().value());
        verify(purchases, never()).findFirstByVoucherIdOrderByCreatedAtDesc(any());
    }

    // The issuer's and operator's tokens never read by ref, even with a console token configured.
    @Test
    void writerTokensNeverReadByRef() {
        assertEquals(401, controller.byRef("pi_3Abc", "Bearer " + OPERATOR).getStatusCode().value());
        assertEquals(401, controller.byRef("pi_3Abc", "Bearer wrong").getStatusCode().value());
        verify(purchases, never()).findByPaymentIntentId(any());
    }

    // An unset console token, or one equal to the read, issuer or operator token, refuses every console call.
    @Test
    void anUnsetOrReusedConsoleTokenRefusesEveryConsoleCall() {
        for (String reused : new String[] {null, "", " ", READ, ISSUER, OPERATOR}) {
            PurchaseStateController c = controller(READ, reused);
            assertEquals(503, c.byVoucher("8027e345", "Bearer " + reused).getStatusCode().value(), "voucher " + reused);
            if (reused != null && !reused.isBlank() && !reused.equals(READ)) {
                assertEquals(401, c.byRef("pi_3Abc", "Bearer " + reused).getStatusCode().value(), "ref " + reused);
            }
        }
        assertEquals(503, controller(null, ISSUER).byRef("pi_3Abc", "Bearer " + ISSUER).getStatusCode().value());
        assertEquals(503, controller(null, OPERATOR).byRef("pi_3Abc", "Bearer " + OPERATOR).getStatusCode().value());
    }

    // With no gateway read token, the console token alone still reads by ref.
    @Test
    void theConsoleReadsByRefWithoutAGatewayToken() {
        when(purchases.findByPaymentIntentId("pi_3Abc")).thenReturn(Optional.of(purchase(1000, null, false)));
        PurchaseStateController consoleOnly = controller(null, CONSOLE);

        assertEquals(200, consoleOnly.byRef("pi_3Abc", "Bearer " + CONSOLE).getStatusCode().value());
        assertEquals(401, consoleOnly.byRef("pi_3Abc", "Bearer " + READ).getStatusCode().value());
    }

    // A PayPal capture id resolves through /ref, because PayPal rows share stripe_purchase (V23).
    @Test
    void aPaypalCaptureResolvesByRefAndItsVoucherByVoucher() {
        StripePurchase paypal = purchase(2500, null, false);
        paypal.setPaymentIntentId(PAYPAL_CAPTURE);
        paypal.setVoucherId("paypal-voucher");
        when(purchases.findByPaymentIntentId(PAYPAL_CAPTURE)).thenReturn(Optional.of(paypal));
        when(purchases.findFirstByVoucherIdOrderByCreatedAtDesc("paypal-voucher")).thenReturn(Optional.of(paypal));

        ResponseEntity<?> byRef = controller.byRef(PAYPAL_CAPTURE, "Bearer " + CONSOLE);
        ResponseEntity<?> byVoucher = controller.byVoucher("paypal-voucher", "Bearer " + CONSOLE);

        assertEquals(200, byRef.getStatusCode().value());
        assertEquals("paypal-voucher", ((PurchaseStateController.PurchaseState) byRef.getBody()).voucher_id());
        assertEquals(PAYPAL_CAPTURE, ((PurchaseStateController.PurchaseState) byVoucher.getBody()).ref());
    }

    // An unknown voucher or ref is 404 to the console.
    @Test
    void anUnknownVoucherOrRefIs404ToTheConsole() {
        when(purchases.findFirstByVoucherIdOrderByCreatedAtDesc(any())).thenReturn(Optional.empty());
        when(purchases.findByPaymentIntentId(any())).thenReturn(Optional.empty());

        assertEquals(404, controller.byVoucher("nope", "Bearer " + CONSOLE).getStatusCode().value());
        assertEquals(404, controller.byRef("pi_unknown", "Bearer " + CONSOLE).getStatusCode().value());
        assertEquals(404, controller.byRef(PAYPAL_CAPTURE, "Bearer " + CONSOLE).getStatusCode().value());
    }

    // Both console answers carry exactly the PurchaseState keys: no account, charge, session, email or draft secret.
    @Test
    void consoleAnswersCarryExactlyThePurchaseStateKeys() throws Exception {
        StripePurchase p = purchase(1000, 300L, false);
        p.setCheckoutSessionId("cs_secret");
        when(purchases.findByPaymentIntentId("pi_3Abc")).thenReturn(Optional.of(p));
        when(purchases.findFirstByVoucherIdOrderByCreatedAtDesc("8027e345")).thenReturn(Optional.of(p));
        java.util.Set<String> expected = java.util.Set.of("voucher_id", "ref", "paid_minor", "currency",
                "refunded_amount_minor", "disputed", "dispute_status", "reversed_at", "backed_minor", "status",
                "created_at", "at_risk", "dispute_reason", "dispute_due_by");
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

        for (ResponseEntity<?> r : List.of(controller.byRef("pi_3Abc", "Bearer " + CONSOLE),
                controller.byVoucher("8027e345", "Bearer " + CONSOLE))) {
            String json = mapper.writeValueAsString(r.getBody());
            java.util.Set<String> keys = new java.util.HashSet<>();
            mapper.readTree(json).fieldNames().forEachRemaining(keys::add);
            assertEquals(expected, keys, json);
            assertFalse(json.contains("acct_") || json.contains("cs_secret") || json.contains("example.invalid"), json);
        }
    }
    // A malformed voucher id is 404 and never reaches the repository: traversal, 65 characters, SQL metacharacters.
    @Test
    void aMalformedVoucherIdIs404WithoutAQuery() {
        for (String bad : new String[] {"../../etc/passwd", "a".repeat(65), "x' OR '1'='1", "v;DROP TABLE x",
                "a%20b", "", "voucher id"}) {
            assertEquals(404, controller.byVoucher(bad, "Bearer " + CONSOLE).getStatusCode().value(), bad);
        }
        verify(purchases, never()).findFirstByVoucherIdOrderByCreatedAtDesc(any());
    }

    // An upper-case UUID is normalised to lower case before the lookup and resolves.
    @Test
    void anUpperCaseUuidResolves() {
        String stored = "3f0c2a1e-9b7d-4c3a-8e2f-0123456789ab";
        when(purchases.findFirstByVoucherIdOrderByCreatedAtDesc(stored)).thenReturn(Optional.of(purchase(1000, null, false)));

        assertEquals(200, controller.byVoucher(stored.toUpperCase(), "Bearer " + CONSOLE).getStatusCode().value());
        verify(purchases).findFirstByVoucherIdOrderByCreatedAtDesc(stored);
    }

    // An opaque voucher token of exactly 64 allowed characters reaches the lookup unchanged.
    @Test
    void aSixtyFourCharacterTokenIsLookedUpAsIs() {
        String token = "Ab_-".repeat(16);
        when(purchases.findFirstByVoucherIdOrderByCreatedAtDesc(token)).thenReturn(Optional.of(purchase(1000, null, false)));

        assertEquals(200, controller.byVoucher(token, "Bearer " + CONSOLE).getStatusCode().value());
    }

    // The gateway's read token is refused on /voucher, so the gateway never gains the by-voucher lookup.
    @Test
    void theGatewayReadTokenIsRefusedOnVoucher() {
        when(purchases.findFirstByVoucherIdOrderByCreatedAtDesc(any())).thenReturn(Optional.of(purchase(1000, null, false)));

        assertEquals(401, controller.byVoucher("8027e345", "Bearer " + READ).getStatusCode().value());
        assertEquals(503, controller(READ, null).byVoucher("8027e345", "Bearer " + READ).getStatusCode().value());
        verify(purchases, never()).findFirstByVoucherIdOrderByCreatedAtDesc(any());
    }

    // With neither token configured, /ref names both tokens in its 503.
    @Test
    void refNamesBothTokensWhenNeitherIsConfigured() {
        ResponseEntity<?> r = controller(null, null).byRef("pi_3Abc", "Bearer x");

        assertEquals(503, r.getStatusCode().value());
        assertEquals(java.util.Map.of("error", "no purchase state read or console token is configured"), r.getBody());
    }
}
