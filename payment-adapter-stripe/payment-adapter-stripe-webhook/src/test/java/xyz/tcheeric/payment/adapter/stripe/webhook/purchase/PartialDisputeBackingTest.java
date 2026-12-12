package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener.ReversedPurchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** payment-adapter#365: a partial dispute holds only its amount; backed = paid - refunded - disputed. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PartialDisputeBackingTest {

    private static final long PAID = 1000L;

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
        row.setAmountMinor(PAID);
        row.setVoucherId("v1");
        row.setStatus(StripePurchase.Status.DISCHARGED);
        when(purchases.findByPaymentIntentId("pi_1")).thenReturn(Optional.of(row));
        when(purchases.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private void dispute(Long amount) {
        listener.onPurchaseReversed(new ReversedPurchase("evt_d", "pi_1", "ch_1", "acct_1", null, amount, true));
    }

    private void refund(long cumulative) {
        listener.onPurchaseReversed(new ReversedPurchase("evt_r", "pi_1", "ch_1", "acct_1", cumulative, PAID, false));
    }

    private PurchaseStateController.PurchaseState state() {
        return PurchaseStateController.PurchaseState.of(row);
    }

    // An open partial dispute holds only the disputed amount; the rest stays spendable.
    @Test
    void anOpenPartialDisputeHoldsOnlyItsAmount() {
        dispute(300L);

        assertThat(state().status()).isEqualTo("DISPUTED");
        assertThat(state().backed_minor()).isEqualTo(700L);
    }

    // A won partial dispute releases the held amount.
    @Test
    void aWonPartialDisputeRestoresTheWholeBacking() {
        dispute(300L);
        listener.onPurchaseDisputeClosed("evt_c", "pi_1", "won");

        assertThat(state().status()).isEqualTo("PAID");
        assertThat(state().backed_minor()).isEqualTo(PAID);
    }

    // A lost partial dispute keeps the disputed amount out of the backing for good.
    @Test
    void aLostPartialDisputeKeepsItsAmountHeld() {
        dispute(300L);
        listener.onPurchaseDisputeClosed("evt_c", "pi_1", "lost");

        assertThat(state().status()).isEqualTo("DISPUTED");
        assertThat(state().backed_minor()).isEqualTo(700L);
    }

    // A partial refund and a partial dispute both come off the backing.
    @Test
    void aPartialRefundAndAPartialDisputeCombine() {
        refund(200L);
        dispute(300L);

        assertThat(state().refunded_amount_minor()).isEqualTo(200L);
        assertThat(state().backed_minor()).isEqualTo(500L);
    }

    // A dispute without an amount, as on every row disputed before V33, holds the whole purchase.
    @Test
    void aDisputeWithoutAnAmountHoldsEverything() {
        dispute(null);

        assertThat(state().backed_minor()).isZero();
    }

    // The backing never goes negative, whatever Stripe reports.
    @Test
    void theBackingNeverGoesNegative() {
        refund(800L);
        dispute(900L);

        assertThat(state().backed_minor()).isZero();
    }

    // The holder sees the remaining spendable amount and still no dispute detail.
    @Test
    void theHolderSeesTheRemainingSpendableAmount() {
        dispute(300L);

        PurchaseStateController.HolderState holder = PurchaseStateController.HolderState.of(state());
        assertThat(holder.backed_minor()).isEqualTo(700L);
        assertThat(holder.disputed()).isTrue();
    }

    // The stall's ledger line carries the remaining spendable amount next to the payment state.
    @Test
    void theStallSeesTheRemainingSpendableAmount() {
        refund(100L);
        dispute(300L);

        StallPurchasesController.StallPurchase line = StallPurchasesController.StallPurchase.of(row);
        assertThat(line.payment()).isEqualTo("DISPUTED");
        assertThat(line.backed_minor()).isEqualTo(600L);
    }
}
