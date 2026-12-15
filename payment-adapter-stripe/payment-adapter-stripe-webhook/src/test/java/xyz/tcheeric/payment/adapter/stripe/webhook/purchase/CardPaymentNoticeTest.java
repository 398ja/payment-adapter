package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import nostr.encryption.Nip59GiftWrapper;
import nostr.event.impl.GenericEvent;
import nostr.event.impl.Rumor;
import nostr.id.Identity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener.ReversedPurchase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * imani-wallet#816: the stall and the holder are told about refunds and disputes, once per fact,
 * in fiat amounts only, with no Stripe id in anything a wallet receives.
 */
class CardPaymentNoticeTest {

    private static final String STALL = "a".repeat(64);
    private static final String HOLDER = "b".repeat(64);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<CardPaymentNotifier.Addressed> sent = new ArrayList<>();
    private RecordingPurchaseListener listener;
    private StripePurchase row;

    @BeforeEach
    void setUp() {
        StripePurchaseRepository purchases = mock(StripePurchaseRepository.class);
        row = new StripePurchase();
        row.setEventId("evt_paid");
        row.setPaymentIntentId("pi_secret_1");
        row.setAmountMinor(1000L);
        row.setCurrency("GBP");
        row.setStallPubkey(STALL);
        row.setRecipientPubkey(HOLDER);
        row.setVoucherId("v-1");
        row.setStatus(StripePurchase.Status.DISCHARGED);
        when(purchases.findByPaymentIntentId("pi_secret_1")).thenReturn(Optional.of(row));
        when(purchases.save(any())).thenAnswer(i -> i.getArgument(0));
        listener = new RecordingPurchaseListener(purchases, mock(ConnectedStripeAccountRepository.class))
                .withNotifier((to, notice) -> sent.add(new CardPaymentNotifier.Addressed(to, notice)));
    }

    private static ReversedPurchase refund(String evt, long cumulative) {
        return new ReversedPurchase(evt, "pi_secret_1", "ch_1", "acct_1", cumulative, cumulative, false);
    }

    private static ReversedPurchase dispute(String evt, Long amount) {
        return new ReversedPurchase(evt, "pi_secret_1", "ch_1", "acct_1", null, amount, true);
    }

    @Test
    void aPartialRefundTellsTheStallAndTheHolderOnce() {
        listener.onPurchaseReversed(refund("evt_r1", 300));

        assertEquals(2, sent.size());
        assertEquals(STALL, sent.get(0).recipientPubkey());
        assertEquals(CardPaymentNotice.Audience.STALL, sent.get(0).notice().audience());
        assertEquals(HOLDER, sent.get(1).recipientPubkey());
        assertEquals(CardPaymentNotice.Audience.HOLDER, sent.get(1).notice().audience());
        CardPaymentNotice n = sent.get(1).notice();
        assertEquals(CardPaymentNotice.Kind.PARTLY_REFUNDED, n.kind());
        assertEquals(300L, n.refundedMinor());
        assertEquals(700L, n.backedMinor());
        assertEquals("gbp", n.currency());
    }

    @Test
    void aRedeliveredRefundSendsNothingMore() {
        listener.onPurchaseReversed(refund("evt_r1", 300));
        listener.onPurchaseReversed(refund("evt_r1", 300));

        assertEquals(2, sent.size());
    }

    @Test
    void aRefundGrowingToTheWholeIsAFullRefundNotice() {
        listener.onPurchaseReversed(refund("evt_r1", 300));
        listener.onPurchaseReversed(refund("evt_r2", 1000));

        assertEquals(4, sent.size());
        assertEquals(CardPaymentNotice.Kind.REFUNDED, sent.get(3).notice().kind());
        assertEquals(0L, sent.get(3).notice().backedMinor());
    }

    @Test
    void aDisputeOpensThenWinsWithOneNoticeEachAndTheRecheckAddsNone() {
        listener.onPurchaseReversed(dispute("evt_d1", 1000L));
        // The #368 re-check re-applies the open dispute under its own synthetic id.
        listener.onPurchaseReversed(dispute("recheck:pi_secret_1:dp_1:needs_response", 1000L));
        listener.onPurchaseDisputeClosed("evt_d2", "pi_secret_1", "won");
        listener.onPurchaseDisputeClosed("recheck:pi_secret_1:dp_1:won", "pi_secret_1", "won");

        assertEquals(4, sent.size());
        assertEquals(CardPaymentNotice.Kind.DISPUTE_OPENED, sent.get(0).notice().kind());
        assertEquals(0L, sent.get(0).notice().backedMinor());
        assertEquals(CardPaymentNotice.Kind.DISPUTE_WON, sent.get(2).notice().kind());
        assertEquals(1000L, sent.get(2).notice().backedMinor());
    }

    @Test
    void aLostDisputeIsItsOwnNotice() {
        listener.onPurchaseReversed(dispute("evt_d1", null));
        listener.onPurchaseDisputeClosed("evt_d2", "pi_secret_1", "lost");

        assertEquals(CardPaymentNotice.Kind.DISPUTE_LOST, sent.get(sent.size() - 1).notice().kind());
    }

    @Test
    void aStallHoldingItsOwnVoucherIsToldOnce() {
        row.setRecipientPubkey(STALL);
        listener.onPurchaseReversed(refund("evt_r1", 300));

        assertEquals(1, sent.size());
    }

    @Test
    void aClaimLinkBuyerWithNoKeyLeavesOnlyTheStall() {
        row.setRecipientPubkey(null);
        listener.onPurchaseReversed(refund("evt_r1", 300));

        assertEquals(1, sent.size());
        assertEquals(CardPaymentNotice.Audience.STALL, sent.get(0).notice().audience());
    }

    @Test
    void theContentCarriesFiatAmountsAndNoStripeIds() throws Exception {
        listener.onPurchaseReversed(dispute("evt_d1", 400L));
        String json = sent.get(1).notice().toJson();
        JsonNode n = JSON.readTree(json);

        assertEquals(CardPaymentNotice.TYPE, n.get("type").asText());
        assertEquals("dispute_opened", n.get("event").asText());
        assertEquals("holder", n.get("audience").asText());
        assertEquals("v-1", n.get("voucher_id").asText());
        assertEquals(600L, n.get("backed_minor").asLong());
        for (String forbidden : List.of("pi_", "ch_", "acct_", "evt_", "dp_", "sat")) {
            assertFalse(json.contains(forbidden), json + " carries " + forbidden);
        }
    }

    @Test
    void theNoticeIdIsStablePerFactAndAudience() {
        row.setRefundedAmountMinor(300L);
        String a = CardPaymentNotice.noticeId(row, CardPaymentNotice.Kind.PARTLY_REFUNDED, CardPaymentNotice.Audience.STALL);
        assertEquals(a, CardPaymentNotice.noticeId(row, CardPaymentNotice.Kind.PARTLY_REFUNDED, CardPaymentNotice.Audience.STALL));
        assertNotEquals(a, CardPaymentNotice.noticeId(row, CardPaymentNotice.Kind.PARTLY_REFUNDED, CardPaymentNotice.Audience.HOLDER));
        row.setRefundedAmountMinor(500L);
        assertNotEquals(a, CardPaymentNotice.noticeId(row, CardPaymentNotice.Kind.PARTLY_REFUNDED, CardPaymentNotice.Audience.STALL));
        assertEquals(32, a.length());
    }

    @Test
    void aStaleRecheckAfterAWonDisputeNeitherReopensItNorNotifiesAgain() {
        listener.onPurchaseReversed(dispute("evt_d1", 1000L));
        listener.onPurchaseDisputeClosed("evt_d2", "pi_secret_1", "won");
        int before = sent.size();
        // #368 re-check, or a delayed dispute.created redelivery, applied after the close.
        listener.onPurchaseReversed(dispute("recheck:pi_secret_1:dp_1:needs_response", 1000L));
        listener.onPurchaseReversed(dispute("evt_d1_late", 1000L));

        assertEquals(StripePurchase.DisputeStatus.WON, row.getDisputeStatus());
        assertFalse(row.isDisputed());
        assertEquals(before, sent.size());
    }

    @Test
    void aStaleRecheckAfterALostDisputeNeitherReopensItNorNotifiesAgain() {
        listener.onPurchaseReversed(dispute("evt_d1", null));
        listener.onPurchaseDisputeClosed("evt_d2", "pi_secret_1", "lost");
        int before = sent.size();
        listener.onPurchaseReversed(dispute("recheck:pi_secret_1:dp_1:needs_response", null));

        assertEquals(StripePurchase.DisputeStatus.LOST, row.getDisputeStatus());
        assertEquals(before, sent.size());
        assertEquals(1, sent.stream().filter(a -> a.notice().kind() == CardPaymentNotice.Kind.DISPUTE_OPENED
                && a.notice().audience() == CardPaymentNotice.Audience.HOLDER).count());
    }

    @Test
    void aRefundAfterAClosedDisputeIsStillRecordedAndTold() {
        listener.onPurchaseReversed(dispute("evt_d1", 1000L));
        listener.onPurchaseDisputeClosed("evt_d2", "pi_secret_1", "won");
        listener.onPurchaseReversed(refund("evt_r1", 300));

        assertEquals(300L, row.getRefundedAmountMinor());
        assertEquals(CardPaymentNotice.Kind.PARTLY_REFUNDED, sent.get(sent.size() - 1).notice().kind());
    }

    @Test
    void theSameFactUnderTwoEventIdsIsClaimedOnceSoOneNoticeIsSent() {
        // Two deliveries of one fact under different ids, both read before either saved: each plans
        // the same notices, and the ledger lets only the first claim through.
        java.util.Set<String> claimed = java.util.concurrent.ConcurrentHashMap.newKeySet();
        listener.withNoticeLedger(claimed::add);
        StripePurchase raced = new StripePurchase();
        raced.setEventId(row.getEventId());
        raced.setAmountMinor(1000L);
        raced.setCurrency("GBP");
        raced.setStallPubkey(STALL);
        raced.setRecipientPubkey(HOLDER);
        raced.setVoucherId("v-1");
        raced.setStatus(StripePurchase.Status.DISCHARGED);
        raced.setRefundedAmountMinor(300L);
        CardPaymentNotice.Snapshot stale = CardPaymentNotice.Snapshot.of(new StripePurchase());
        List<CardPaymentNotifier.Addressed> first = CardPaymentNotifier.plan("evt_r1", raced, stale);
        List<CardPaymentNotifier.Addressed> second = CardPaymentNotifier.plan("recheck:pi_secret_1:300", raced, stale);
        assertEquals(first.stream().map(a -> a.notice().noticeId()).toList(),
                second.stream().map(a -> a.notice().noticeId()).toList());

        CardPaymentNotifier sink = (to, notice) -> sent.add(new CardPaymentNotifier.Addressed(to, notice));
        CardPaymentNotifier.AfterCommit.run(first, sink, claimed::add);
        CardPaymentNotifier.AfterCommit.run(second, sink, claimed::add);

        assertEquals(2, sent.size());
    }

    @Test
    void theWrapOpensForTheRecipientOnlyAndIsSealedByThisService() throws Exception {
        Identity service = Identity.generateRandomIdentity();
        Identity holder = Identity.generateRandomIdentity();
        GatewayFulfilmentClient signer = new GatewayFulfilmentClient("http://gw", service.getPrivateKey().toString(),
                Duration.ofSeconds(1));
        NostrCardPaymentNotifier notifier = new NostrCardPaymentNotifier("http://gc/", service.getPrivateKey().toString(),
                signer, Duration.ofSeconds(1));
        CardPaymentNotice notice = CardPaymentNotice.of(CardPaymentNotice.Kind.DISPUTE_OPENED,
                CardPaymentNotice.Audience.HOLDER, "evt_1", row);

        GenericEvent wrap = notifier.wrap(holder.getPublicKey().toString(), notice);
        Rumor opened = new Nip59GiftWrapper(holder).unwrap(wrap);

        assertEquals(1059, wrap.getKind());
        assertEquals(service.getPublicKey(), opened.getPubKey());
        assertEquals(notice.toJson(), opened.getContent());
        String body = NostrCardPaymentNotifier.indexBody(wrap);
        assertTrue(JSON.readTree(body).has("createdAt"));
        assertTrue(JSON.readTree(body).has("sig"));
        assertFalse(body.contains("pi_secret_1"));
    }
}
