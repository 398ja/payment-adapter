package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseStateControllerTest.nip98;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import nostr.crypto.schnorr.Schnorr;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.gifting.Nip98Verifier;

/** imani-wallet#817: a stall's card reversals on issued vouchers, for its wallet and the console. */
class StallReversalsControllerTest {

    static final long NOW = PurchaseStateControllerTest.NOW;
    static final byte[] STALL_SK = PurchaseStateControllerTest.STALL_SK;
    static final byte[] OTHER_SK = PurchaseStateControllerTest.OTHER_SK;
    static final String ORIGIN = PurchaseStateControllerTest.ORIGIN;
    static final String CONSOLE = "console-token";

    final StripePurchaseRepository purchases = mock(StripePurchaseRepository.class);
    String stall;

    @BeforeEach
    void setUp() throws Exception {
        stall = HexFormat.of().formatHex(Schnorr.genPubKey(STALL_SK));
    }

    StallReversalsController controller(List<String> origins, String console) {
        return new StallReversalsController(purchases,
                new Nip98Verifier(Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC)), origins,
                new PurchaseStateController.Credentials("read-token", console, "issuer-token", "operator-token"));
    }

    StallReversalsController controller() {
        return controller(List.of(ORIGIN), CONSOLE);
    }

    static StripePurchase sale(String voucher, long paid, Long refunded, boolean disputed, Long disputedAmount,
            String reversedAt) {
        StripePurchase p = PurchaseStateControllerTest.purchase(paid, refunded, disputed);
        p.setVoucherId(voucher);
        p.setDisputedAmountMinor(disputedAmount);
        if (disputed) p.setDisputeStatus(StripePurchase.DisputeStatus.OPEN);
        p.setReversedAt(reversedAt == null ? null : Instant.parse(reversedAt));
        return p;
    }

    String url(String query) {
        return ORIGIN + PurchaseStateController.PREFIX + "/stall/" + stall + "/reversals" + query;
    }

    void stubSales() {
        when(purchases.findReversedByStall(eq(stall), any(), any())).thenReturn(List.of(
                sale("v-paid", 1000, null, false, null, null),
                sale("v-refund", 1000, 300L, false, null, "2026-12-01T10:00:00Z"),
                sale("v-partial-dispute", 2000, null, true, 500L, "2026-12-10T10:00:00Z"),
                sale("v-whole-dispute", 1500, null, true, null, "2026-11-20T10:00:00Z")));
    }

    @Test
    void aStallReadsItsReversalsWithPartialsAtTheDisputedAmount() throws Exception {
        stubSales();
        ResponseEntity<?> r = controller().reversals(stall, null, null, nip98(STALL_SK, url(""), "GET", NOW));

        assertEquals(200, r.getStatusCode().value());
        StallReversalsController.Report report = (StallReversalsController.Report) r.getBody();
        assertEquals(List.of("v-partial-dispute", "v-refund", "v-whole-dispute"),
                report.entries().stream().map(StallReversalsController.Reversal::voucher_id).toList());
        StallReversalsController.Reversal partial = report.entries().get(0);
        assertEquals(500, partial.amount_minor());
        assertEquals(2000, partial.paid_minor());
        assertEquals("dispute", partial.reason());
        assertEquals("OPEN", partial.dispute_status());
        assertEquals("refund", report.entries().get(1).reason());
        assertEquals(300, report.entries().get(1).amount_minor());
        assertEquals(1500, report.entries().get(2).amount_minor());
        assertEquals(List.of(new StallReversalsController.Total("gbp", 2300, 3)), report.totals());
    }

    @Test
    void theResponseCarriesNoStripeIdsOrBuyerData() throws Exception {
        stubSales();
        ResponseEntity<?> r = controller().reversals(stall, null, null, "Bearer " + CONSOLE);
        String json = new ObjectMapper().findAndRegisterModules().writeValueAsString(r.getBody());
        assertFalse(json.contains("pi_"), json);
        assertFalse(json.contains("acct_"), json);
        assertFalse(json.contains("buyer@"), json);
    }

    @Test
    void aPeriodFiltersOnTheReversalDate() throws Exception {
        stubSales();
        String q = "?from=2026-12-01&to=2026-12-05T00:00:00Z";
        ResponseEntity<?> r = controller().reversals(stall, "2026-12-01", "2026-12-05T00:00:00Z",
                nip98(STALL_SK, url(q), "GET", NOW));
        StallReversalsController.Report report = (StallReversalsController.Report) r.getBody();
        assertEquals(List.of("v-refund"),
                report.entries().stream().map(StallReversalsController.Reversal::voucher_id).toList());
    }

    @Test
    void aDateOnlyEndIsInclusiveOfThatDayAsTheConsoleSendsIt() throws Exception {
        stubSales();
        String q = "?from=2026-11-01&to=2026-12-10";
        ResponseEntity<?> r = controller().reversals(stall, "2026-11-01", "2026-12-10",
                nip98(STALL_SK, url(q), "GET", NOW));
        StallReversalsController.Report report = (StallReversalsController.Report) r.getBody();
        assertEquals(List.of("v-partial-dispute", "v-refund", "v-whole-dispute"),
                report.entries().stream().map(StallReversalsController.Reversal::voucher_id).toList());
    }

    @Test
    void totalsCoverEveryReversalAndACappedListSaysItIsTruncated() throws Exception {
        java.util.List<StripePurchase> many = new java.util.ArrayList<>();
        for (int i = 0; i < StallReversalsController.MAX_ENTRIES + 50; i++) {
            many.add(sale("v-" + i, 1000, 100L, false, null, Instant.parse("2026-12-01T00:00:00Z").plusSeconds(i).toString()));
        }
        when(purchases.findReversedByStall(eq(stall), any(), any())).thenReturn(many);
        StallReversalsController.Report report = (StallReversalsController.Report) controller()
                .reversals(stall, null, null, "Bearer " + CONSOLE).getBody();
        assertEquals(StallReversalsController.MAX_ENTRIES, report.entries().size());
        assertEquals(true, report.truncated());
        assertEquals(List.of(new StallReversalsController.Total("gbp", 25_000, 250)), report.totals());
        assertEquals("v-249", report.entries().get(0).voucher_id());
    }

    @Test
    void theQueryIsByReversalDateNotBySaleDate() throws Exception {
        when(purchases.findReversedByStall(eq(stall), any(), any())).thenReturn(List.of());
        controller().reversals(stall, "2026-12-01", "2026-12-05", "Bearer " + CONSOLE);
        verify(purchases).findReversedByStall(stall, Instant.parse("2026-12-01T00:00:00Z"),
                Instant.parse("2026-12-06T00:00:00Z"));
        verify(purchases, never()).findTop200ByStallPubkeyAndVoucherIdIsNotNullOrderByCreatedAtDesc(any());
    }

    @Test
    void aWonDisputeCountsOnlyItsRefund() throws Exception {
        StripePurchase won = sale("v-won", 1000, 200L, false, 1000L, "2026-12-01T10:00:00Z");
        won.setDisputeStatus(StripePurchase.DisputeStatus.WON);
        when(purchases.findReversedByStall(eq(stall), any(), any())).thenReturn(List.of(won));
        StallReversalsController.Report report = (StallReversalsController.Report) controller()
                .reversals(stall, null, null, "Bearer " + CONSOLE).getBody();
        assertEquals(1, report.entries().size());
        assertEquals(200, report.entries().get(0).amount_minor());
        assertEquals("refund", report.entries().get(0).reason());
    }

    @Test
    void anotherKeyIsForbiddenAndNoCredentialIsUnauthorized() throws Exception {
        assertEquals(403, controller().reversals(stall, null, null, nip98(OTHER_SK, url(""), "GET", NOW))
                .getStatusCode().value());
        assertEquals(401, controller().reversals(stall, null, null, null).getStatusCode().value());
        // a proof for the URL without the query cannot read a filtered period
        assertEquals(401, controller().reversals(stall, "2026-12-01", null, nip98(STALL_SK, url(""), "GET", NOW))
                .getStatusCode().value());
        verify(purchases, never()).findTop200ByStallPubkeyAndVoucherIdIsNotNullOrderByCreatedAtDesc(any());
    }

    @Test
    void writerAndGatewayTokensAreRefused() {
        for (String token : List.of("read-token", "issuer-token", "operator-token")) {
            assertEquals(401, controller().reversals(stall, null, null, "Bearer " + token).getStatusCode().value());
        }
        StallReversalsController shared = controller(List.of(ORIGIN), "issuer-token");
        assertEquals(401, shared.reversals(stall, null, null, "Bearer issuer-token").getStatusCode().value());
    }

    @Test
    void unconfiguredIs503AndMalformedInputIs400() throws Exception {
        assertEquals(503, controller(List.of(), null).reversals(stall, null, null, "Bearer x").getStatusCode().value());
        assertEquals(400, controller().reversals("nothex", null, null, "Bearer " + CONSOLE).getStatusCode().value());
        assertEquals(400, controller().reversals(stall, "yesterday", null, "Bearer " + CONSOLE).getStatusCode().value());
    }
}
