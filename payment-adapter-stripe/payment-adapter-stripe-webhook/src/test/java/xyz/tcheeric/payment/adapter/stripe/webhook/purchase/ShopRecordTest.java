package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseController.OwedPurchase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * imani-wallet#834 (custody K4): the sale nonce reaches purchase-issuer, every checkout carries one
 * only with shop records on, and a purchase the stall never signed is refunded, never from under a
 * coupon. Stripe is a fake throughout; ids are TEST-ONLY.
 */
class ShopRecordTest {

    private static final String PI = "pi_3ShopRecordTestOnly01";

    private static StripePurchase row(StripePurchase.Status status, String voucherId) {
        StripePurchase p = new StripePurchase();
        p.setEventId("evt_834");
        p.setStatus(status);
        p.setVoucherId(voucherId);
        p.setPaymentIntentId(PI);
        p.setConnectedAccountId("acct_test834");
        return p;
    }

    private static StripePurchaseRepository repoWith(StripePurchase p) {
        StripePurchaseRepository repo = mock(StripePurchaseRepository.class);
        when(repo.lockByEventId("evt_834")).thenReturn(Optional.ofNullable(p));
        return repo;
    }

    @Test
    void sale_nonce_is_recorded_only_in_the_record_charset() {
        assertEquals("sale-834_a", RecordingPurchaseListener.saleOf(Map.of("imani_sale", "sale-834_a")));
        assertNull(RecordingPurchaseListener.saleOf(Map.of("imani_sale", "bad nonce\"")));
        assertNull(RecordingPurchaseListener.saleOf(Map.of()));
        assertNull(RecordingPurchaseListener.saleOf(null));
    }

    @Test
    void flag_off_stores_no_sale_so_a_reused_nonce_cannot_wedge_the_webhook() {
        Map<String, String> md = Map.of("imani_sale", "same-nonce");
        RecordingPurchaseListener off = new RecordingPurchaseListener(null, null);
        assertNull(off.saleToStore(md));
        assertNull(off.saleToStore(md));
        assertEquals("same-nonce", new RecordingPurchaseListener(null, null).withShopRecords(true).saleToStore(md));
    }

    @Test
    void owed_purchase_carries_the_sale_and_no_raw_session() {
        StripePurchase p = row(StripePurchase.Status.OWED, null);
        p.setImaniSale("sale-834_a");
        OwedPurchase owed = OwedPurchase.of(p);
        assertEquals("sale-834_a", owed.sale());
    }

    @Test
    void checkout_mints_a_sale_nonce_only_with_shop_records_on() {
        PurchaseCheckoutController off = new PurchaseCheckoutController(null, null, null);
        off.setShopRecord(false, false);
        assertNull(off.saleFor(null));
        assertEquals("till-sale", off.saleFor("till-sale"));

        PurchaseCheckoutController on = new PurchaseCheckoutController(null, null, null);
        on.setShopRecord(true, true);
        String a = on.saleFor(null);
        assertTrue(a.matches("^[A-Za-z0-9_-]{1,128}$"), a);
        assertTrue(!a.equals(on.saleFor(null)), "fresh per checkout");
        // Never the caller's: a public nonce reused by a buyer would freeze a real sale (review H1).
        String reused = on.saleFor("real-sale-nonce");
        assertTrue(!reused.equals("real-sale-nonce"));
        assertTrue(reused.matches("^[A-Za-z0-9_-]{1,128}$"));
    }

    @Test
    void refund_reads_the_row_under_a_write_lock() throws Exception {
        StripePurchase p = row(StripePurchase.Status.OWED, null);
        StripePurchaseRepository repo = repoWith(p);
        new ShopRecordRefunds(repo, (a, b, c) -> 1L).refund("evt_834");
        verify(repo).lockByEventId("evt_834");
        verify(repo, never()).findByEventId(any());
    }

    @Test
    void lock_query_is_pessimistic_write() throws Exception {
        var m = StripePurchaseRepository.class.getMethod("lockByEventId", String.class);
        assertEquals(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE,
                m.getAnnotation(org.springframework.data.jpa.repository.Lock.class).value());
    }

    @Test
    void shop_records_without_pi_sale_metadata_refuse_to_boot() {
        PurchaseCheckoutController c = new PurchaseCheckoutController(null, null, null);
        assertThrows(IllegalStateException.class, () -> c.setShopRecord(true, false));
    }

    @Test
    void refunds_a_coupon_free_purchase_once_on_the_connected_account() throws Exception {
        StripePurchase p = row(StripePurchase.Status.OWED, null);
        StripePurchaseRepository repo = repoWith(p);
        AtomicInteger calls = new AtomicInteger();
        ShopRecordRefunds refunds = new ShopRecordRefunds(repo, (acct, pi, key) -> {
            calls.incrementAndGet();
            assertEquals("acct_test834", acct);
            assertEquals(PI, pi);
            assertEquals("imani-834-shop-record-refund:evt_834", key);
            return 2500L;
        });
        assertEquals(ShopRecordRefunds.Result.REFUNDED, refunds.refund("evt_834"));
        assertEquals(StripePurchase.Status.REFUNDED, p.getStatus());
        assertEquals(2500L, p.getRefundedAmountMinor());
        assertEquals(ShopRecordRefunds.Result.ALREADY_REFUNDED, refunds.refund("evt_834"));
        assertEquals(1, calls.get());
    }

    @Test
    void never_refunds_from_under_a_coupon_or_a_mint_in_flight() throws Exception {
        for (StripePurchase p : new StripePurchase[] {
                row(StripePurchase.Status.ISSUING, null),
                row(StripePurchase.Status.ISSUED, "v1"),
                row(StripePurchase.Status.DISCHARGED, "v1"),
                row(StripePurchase.Status.NEEDS_ATTENTION, "v1"),
        }) {
            StripePurchaseRepository repo = repoWith(p);
            ShopRecordRefunds.RefundSource stripe = mock(ShopRecordRefunds.RefundSource.class);
            assertEquals(ShopRecordRefunds.Result.NOT_ALLOWED, new ShopRecordRefunds(repo, stripe).refund("evt_834"));
            verify(stripe, never()).refundInFull(any(), any(), any());
            verify(repo, never()).save(any());
        }
    }

    @Test
    void a_paypal_purchase_is_not_refunded_here() throws Exception {
        StripePurchase p = row(StripePurchase.Status.OWED, null);
        p.setProcessor("paypal");
        ShopRecordRefunds.RefundSource stripe = mock(ShopRecordRefunds.RefundSource.class);
        assertEquals(ShopRecordRefunds.Result.NOT_ALLOWED, new ShopRecordRefunds(repoWith(p), stripe).refund("evt_834"));
        verify(stripe, never()).refundInFull(any(), any(), any());
    }

    @Test
    void stripe_down_changes_nothing() throws Exception {
        StripePurchase p = row(StripePurchase.Status.OWED, null);
        StripePurchaseRepository repo = repoWith(p);
        ShopRecordRefunds refunds = new ShopRecordRefunds(repo, (a, b, c) -> {
            throw new ShopRecordRefunds.RefundFailed("down", null);
        });
        assertEquals(ShopRecordRefunds.Result.UNAVAILABLE, refunds.refund("evt_834"));
        assertEquals(StripePurchase.Status.OWED, p.getStatus());
        verify(repo, never()).save(any());
    }

    @Test
    void unknown_purchase() {
        ShopRecordRefunds.RefundSource stripe = mock(ShopRecordRefunds.RefundSource.class);
        assertEquals(ShopRecordRefunds.Result.UNKNOWN_PURCHASE, new ShopRecordRefunds(repoWith(null), stripe).refund("evt_834"));
    }
}
