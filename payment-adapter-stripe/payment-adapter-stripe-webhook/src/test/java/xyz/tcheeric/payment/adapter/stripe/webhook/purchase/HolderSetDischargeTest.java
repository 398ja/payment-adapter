package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A card purchase whose coupon was minted into the wallet's holder set (#358) has no DM, so no
 * completed send answers its request and CardPaidNotIssued fired forever (staging 2026-12-09,
 * evt_1Ukh8TLHE9AvsgYYhjQKN57f, voucher 0b01061c: "Refused discharge ...: no completed send
 * answers its request" every 5 minutes). Its evidence is the holder set gateway-customer recorded,
 * which core reads itself: never the issuer's word.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class HolderSetDischargeTest {

    private static final String EVENT = "evt_1Ukh8TLHE9AvsgYYhjQKN57f";
    private static final String REQUEST = "a6c9422eb46dfcc3fe9d04950584eb7a";
    private static final String STALL = "1c4be7be8c27506e0ce4b7df7c051c7a7f50e650bdf8d9305a63324febafead1";
    private static final String BUYER = "cd082368fedc" + "0".repeat(52);
    private static final String VOUCHER = "0b01061c-aa17-4f3a-8536-9abf828864bb";
    private static final String OWN = "e".repeat(64);

    @Mock private StripePurchaseRepository purchases;
    @Mock private GatewayFulfilmentClient fulfilment;

    private PurchaseDischargeService service;
    private StripePurchase row;

    @BeforeEach
    void anIssuedHolderSetPurchase() {
        service = new PurchaseDischargeService(purchases, fulfilment);
        row = new StripePurchase();
        row.setEventId(EVENT);
        row.setPaymentRequestId(REQUEST);
        row.setStatus(StripePurchase.Status.ISSUED);
        row.setRecipientPubkey(BUYER);
        row.setStallPubkey(STALL);
        row.setVoucherId(VOUCHER);
        row.setAmountMinor(520L);
        row.setCurrency("gbp");
        row.setHolderQuotePubkey("02540bb775ce" + "1".repeat(54));
        row.setHolderLockKey("03" + "2".repeat(64));
        row.setCreatedAt(java.time.Instant.now().minusSeconds(3600));
        when(purchases.findByEventId(EVENT)).thenReturn(Optional.of(row));
        when(purchases.save(any())).thenAnswer(i -> i.getArgument(0));
        when(fulfilment.publicKeyHex()).thenReturn(OWN);
    }

    private static GatewayFulfilmentClient.Answer unpaid() {
        return new GatewayFulfilmentClient.Answer(Fulfilment.NOT_FULFILLED, STALL, null, 0L, "GBP", "unpaid", OWN, List.of());
    }

    private static GatewayFulfilmentClient.Answer paidTo(String recipient, String voucher) {
        return new GatewayFulfilmentClient.Answer(Fulfilment.FULFILLED, STALL, recipient, 520L, "GBP", null, OWN,
                List.of(voucher));
    }

    // RED before the fix: the staging rows. Now core is asked to read the holder set, and once it
    // has, the verdict counts the coupon and the purchase closes.
    @Test
    void anIssuedHolderSetPurchaseIsDischargedOnceCoreHasReadItsHolderSet() {
        when(fulfilment.check(REQUEST)).thenReturn(unpaid(), paidTo(BUYER, VOUCHER));
        when(fulfilment.recordHolderSet(REQUEST, VOUCHER)).thenReturn(GatewayFulfilmentClient.HolderSet.RECORDED);

        assertEquals(PurchaseDischargeService.Result.DISCHARGED, service.discharge(EVENT, VOUCHER, STALL));
        assertEquals(StripePurchase.Status.DISCHARGED, row.getStatus());
    }

    @Test
    void theRecheckSweepDischargesAStuckHolderSetPurchase() {
        when(purchases.findIssuedDueForRecheck(eq(StripePurchase.Status.ISSUED), any(), any(), any()))
                .thenReturn(List.of(row));
        when(fulfilment.check(REQUEST)).thenReturn(unpaid(), paidTo(BUYER, VOUCHER));
        when(fulfilment.recordHolderSet(REQUEST, VOUCHER)).thenReturn(GatewayFulfilmentClient.HolderSet.RECORDED);

        assertEquals(1, service.recheckIssued(java.time.Instant.now()));
        assertEquals(StripePurchase.Status.DISCHARGED, row.getStatus());
    }

    // Core read the holder set and refused it: the debt stands, recorded for a person, and the
    // row stays counted by CardPaidNotIssued.
    @Test
    void aHolderSetCoreRefusesStaysUndischarged() {
        when(fulfilment.check(REQUEST)).thenReturn(unpaid());
        when(fulfilment.recordHolderSet(REQUEST, VOUCHER)).thenReturn(GatewayFulfilmentClient.HolderSet.REFUSED);

        assertEquals(PurchaseDischargeService.Result.REFUSED, service.discharge(EVENT, VOUCHER, STALL));
        assertEquals(StripePurchase.Status.ISSUED, row.getStatus());
        assertEquals(1, row.getAttempts());
    }

    // An outage, or a core without the endpoint yet: nothing learned, nobody accused.
    @Test
    void aCoreThatCannotRecordLeavesItUnverifiableWithAttemptsUnchanged() {
        when(fulfilment.check(REQUEST)).thenReturn(unpaid());
        when(fulfilment.recordHolderSet(REQUEST, VOUCHER)).thenReturn(GatewayFulfilmentClient.HolderSet.UNAVAILABLE);

        assertEquals(PurchaseDischargeService.Result.UNVERIFIABLE, service.discharge(EVENT, VOUCHER, STALL));
        assertEquals(StripePurchase.Status.ISSUED, row.getStatus());
        assertEquals(0, row.getAttempts());
    }

    // The ROW's coupon is the one asked about, not whatever the caller names.
    @Test
    void theRowsOwnCouponIsTheOneAskedAbout() {
        when(fulfilment.check(REQUEST)).thenReturn(unpaid(), paidTo(BUYER, VOUCHER));
        when(fulfilment.recordHolderSet(REQUEST, VOUCHER)).thenReturn(GatewayFulfilmentClient.HolderSet.RECORDED);

        assertEquals(PurchaseDischargeService.Result.DISCHARGED, service.discharge(EVENT, "another", STALL));
        verify(fulfilment, never()).recordHolderSet(REQUEST, "another");
    }

    // Recording is not the verdict: value counted to anyone but the buyer does not close it.
    @Test
    void aVerdictPayingAnotherKeyStillDoesNotDischarge() {
        when(fulfilment.check(REQUEST)).thenReturn(unpaid(), paidTo("a".repeat(64), VOUCHER));
        when(fulfilment.recordHolderSet(REQUEST, VOUCHER)).thenReturn(GatewayFulfilmentClient.HolderSet.RECORDED);

        assertEquals(PurchaseDischargeService.Result.REFUSED, service.discharge(EVENT, VOUCHER, STALL));
        assertEquals(StripePurchase.Status.ISSUED, row.getStatus());
    }

    // ─── rows without a holder block are untouched ───

    @Test
    void aPurchaseWithoutAHolderBlockNeverCallsRecordHolderSet() {
        row.setHolderQuotePubkey(null);
        row.setHolderLockKey(null);
        when(fulfilment.check(REQUEST)).thenReturn(unpaid());

        assertEquals(PurchaseDischargeService.Result.REFUSED, service.discharge(EVENT, VOUCHER, STALL));
        verify(fulfilment, never()).recordHolderSet(anyString(), anyString());
    }

    @Test
    void aHalfHolderBlockNeverCallsRecordHolderSet() {
        row.setHolderLockKey(null);
        when(fulfilment.check(REQUEST)).thenReturn(unpaid());

        assertEquals(PurchaseDischargeService.Result.REFUSED, service.discharge(EVENT, VOUCHER, STALL));
        verify(fulfilment, never()).recordHolderSet(anyString(), anyString());
    }

    // Already fulfilled by a send: core is not asked about a holder set at all.
    @Test
    void aFulfilledVerdictNeverCallsRecordHolderSet() {
        when(fulfilment.check(REQUEST)).thenReturn(paidTo(BUYER, VOUCHER));

        assertEquals(PurchaseDischargeService.Result.DISCHARGED, service.discharge(EVENT, VOUCHER, STALL));
        verify(fulfilment, never()).recordHolderSet(anyString(), anyString());
    }
}
