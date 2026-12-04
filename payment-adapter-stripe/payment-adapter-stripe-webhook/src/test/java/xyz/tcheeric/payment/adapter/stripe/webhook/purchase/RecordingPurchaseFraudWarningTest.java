package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase.AttentionReason;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener.FraudWarning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * payment-adapter#351: an early fraud warning holds a purchase. Not yet minted, it is parked for a
 * person; already minted, it keeps its coupon and the warning makes it verify as at_risk. It never
 * downgrades a dispute or a refund, and a second warning changes nothing.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RecordingPurchaseFraudWarningTest {

    @Mock private StripePurchaseRepository purchases;
    @Mock private ConnectedStripeAccountRepository accounts;

    private RecordingPurchaseListener listener;
    private StripePurchase row;

    @BeforeEach
    void setUp() {
        listener = new RecordingPurchaseListener(purchases, accounts);
        row = new StripePurchase();
        row.setEventId("evt_paid");
        row.setPaymentIntentId("pi_1");
        row.setAmountMinor(500L);
        row.setCreatedAt(Instant.now());
        row.setStatus(StripePurchase.Status.OWED);
        when(purchases.findByPaymentIntentId("pi_1")).thenReturn(Optional.of(row));
        when(purchases.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private static FraudWarning warning(boolean actionable) {
        return new FraudWarning("evt_efw", "pi_1", "ch_1", "acct_1", "made_with_stolen_card", actionable);
    }

    // An owed purchase is parked, so no worker can claim and mint it for whoever holds the stolen card.
    @Test
    void anOwedPurchaseIsParkedBeforeItIsMinted() {
        listener.onPurchaseFraudWarning(warning(true));

        assertEquals(StripePurchase.Status.NEEDS_ATTENTION, row.getStatus());
        assertEquals(AttentionReason.FRAUD_WARNING_BEFORE_ISSUE, row.getAttentionReason());
        assertNotNull(row.getFraudWarningAt());
        assertEquals("made_with_stolen_card", row.getFraudWarningType());
        assertTrue(row.hasOpenFraudWarning(Instant.now()));
    }

    // A purchase the issuer refused (BLOCKED) has nothing in flight either, so it is parked too.
    @Test
    void aBlockedPurchaseIsParkedToo() {
        row.setStatus(StripePurchase.Status.BLOCKED);

        listener.onPurchaseFraudWarning(warning(true));

        assertEquals(StripePurchase.Status.NEEDS_ATTENTION, row.getStatus());
    }

    // ISSUING belongs to the worker minting it: the warning is recorded, the status is left for the discharge.
    @Test
    void aMintInFlightIsRecordedButNotParked() {
        row.setStatus(StripePurchase.Status.ISSUING);

        listener.onPurchaseFraudWarning(warning(true));

        assertEquals(StripePurchase.Status.ISSUING, row.getStatus());
        assertNotNull(row.getFraudWarningAt());
    }

    // A coupon exists: it is kept, and the recorded warning is what blocks it at verification.
    @Test
    void anIssuedPurchaseKeepsItsStatusAndIsMarked() {
        row.setStatus(StripePurchase.Status.DISCHARGED);
        row.setVoucherId("v1");

        listener.onPurchaseFraudWarning(warning(true));

        assertEquals(StripePurchase.Status.DISCHARGED, row.getStatus());
        assertNull(row.getAttentionReason());
        assertTrue(row.hasOpenFraudWarning(Instant.now()));
    }

    // A warning arriving after the dispute (networks do not sync them) never undoes the dispute.
    @Test
    void neverDowngradesADisputedPurchase() {
        row.setDisputed(true);
        row.setDisputeStatus(StripePurchase.DisputeStatus.OPEN);

        listener.onPurchaseFraudWarning(warning(true));

        assertTrue(row.isDisputed());
        assertEquals(StripePurchase.Status.OWED, row.getStatus());
        assertNull(row.getAttentionReason());
    }

    // Already refunded before issue: REFUNDED is terminal, and the warning is only recorded beside it.
    @Test
    void neverTouchesARefundedPurchase() {
        row.setStatus(StripePurchase.Status.REFUNDED);
        row.setRefundedAmountMinor(500L);

        listener.onPurchaseFraudWarning(warning(true));

        assertEquals(StripePurchase.Status.REFUNDED, row.getStatus());
    }

    // Stripe's actionable=false means the charge is already refunded or disputed: record, park nothing.
    @Test
    void aNonActionableWarningIsRecordedOnly() {
        listener.onPurchaseFraudWarning(warning(false));

        assertEquals(StripePurchase.Status.OWED, row.getStatus());
        assertNotNull(row.getFraudWarningAt());
    }

    // The first warning wins: a redelivery or a second warning writes nothing.
    @Test
    void aSecondWarningChangesNothing() {
        Instant first = Instant.parse("2026-12-01T10:00:00Z");
        row.setFraudWarningAt(first);

        listener.onPurchaseFraudWarning(warning(true));

        assertEquals(first, row.getFraudWarningAt());
        assertEquals(StripePurchase.Status.OWED, row.getStatus());
        verify(purchases, never()).save(any());
    }

    // A warning for a payment Imani never recorded is acknowledged, not refused: a retry cannot help.
    @Test
    void anUnknownPaymentIsAcknowledged() {
        when(purchases.findByPaymentIntentId("pi_1")).thenReturn(Optional.empty());

        listener.onPurchaseFraudWarning(warning(true));

        verify(purchases, never()).save(any());
    }
}
