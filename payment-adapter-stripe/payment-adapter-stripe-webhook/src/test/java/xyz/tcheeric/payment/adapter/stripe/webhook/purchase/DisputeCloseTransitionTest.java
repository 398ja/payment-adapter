package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase.DisputeStatus;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener.ReversedPurchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** payment-adapter#364: each Stripe dispute close status, its replay, and the fail-closed default. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DisputeCloseTransitionTest {

    @Mock private StripePurchaseRepository purchases;
    @Mock private ConnectedStripeAccountRepository accounts;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private RecordingPurchaseListener listener;
    private StripePurchase row;

    @BeforeEach
    void setUp() {
        Metrics.addRegistry(registry);
        listener = new RecordingPurchaseListener(purchases, accounts);
        row = new StripePurchase();
        row.setEventId("evt_paid");
        row.setPaymentIntentId("pi_1");
        row.setAmountMinor(500L);
        row.setVoucherId("v1");
        row.setStatus(StripePurchase.Status.DISCHARGED);
        when(purchases.findByPaymentIntentId("pi_1")).thenReturn(Optional.of(row));
        when(purchases.save(any())).thenAnswer(i -> i.getArgument(0));
        listener.onPurchaseReversed(new ReversedPurchase("evt_d", "pi_1", "ch_1", "acct_1", null, 500L, true));
    }

    @AfterEach
    void tearDown() {
        Metrics.removeRegistry(registry);
    }

    // An inquiry closed as warning_closed means the merchant kept the money: the voucher is spendable again.
    @Test
    void warningClosedRestoresTheBacking() {
        listener.onPurchaseDisputeClosed("evt_c", "pi_1", "warning_closed");

        assertThat(row.isDisputed()).isFalse();
        assertThat(row.getDisputeStatus()).isEqualTo(DisputeStatus.WON);
    }

    // A lost dispute keeps the purchase blocked.
    @Test
    void lostKeepsTheBlock() {
        listener.onPurchaseDisputeClosed("evt_c", "pi_1", "lost");

        assertThat(row.isDisputed()).isTrue();
        assertThat(row.getDisputeStatus()).isEqualTo(DisputeStatus.LOST);
    }

    // A status that is still being fought changes nothing on an open dispute and saves nothing.
    @Test
    void stillOpenStatusesKeepTheBlockAndChangeNothing() {
        listener.onPurchaseDisputeClosed("evt_c", "pi_1", "warning_needs_response");
        listener.onPurchaseDisputeClosed("evt_c2", "pi_1", "warning_under_review");

        assertThat(row.isDisputed()).isTrue();
        assertThat(row.getDisputeStatus()).isEqualTo(DisputeStatus.OPEN);
        verify(purchases, times(1)).save(any());
    }

    // An unknown status keeps the block, never throws, and is counted with its raw status.
    @Test
    void anUnknownStatusFailsClosedAndIsCounted() {
        listener.onPurchaseDisputeClosed("evt_c", "pi_1", "brand_new_status");

        assertThat(row.isDisputed()).isTrue();
        assertThat(row.getDisputeStatus()).isEqualTo(DisputeStatus.OPEN);
        assertThat(registry.counter(RecordingPurchaseListener.UNKNOWN_DISPUTE_STATUS_METRIC,
                "status", "brand_new_status").count()).isEqualTo(1.0);
    }

    // An unknown status after a loss never restores anything.
    @Test
    void anUnknownStatusAfterALossKeepsItLost() {
        listener.onPurchaseDisputeClosed("evt_c", "pi_1", "lost");
        listener.onPurchaseDisputeClosed("evt_c2", "pi_1", null);

        assertThat(row.isDisputed()).isTrue();
        assertThat(row.getDisputeStatus()).isEqualTo(DisputeStatus.LOST);
    }

    // A replayed close is a no-op: the second delivery saves nothing.
    @Test
    void aReplayedCloseIsIdempotent() {
        listener.onPurchaseDisputeClosed("evt_c", "pi_1", "warning_closed");
        listener.onPurchaseDisputeClosed("evt_c", "pi_1", "warning_closed");
        listener.onPurchaseDisputeClosed("evt_c", "pi_1", "lost");

        assertThat(row.isDisputed()).isFalse();
        verify(purchases, times(2)).save(any());
    }

    // A close for a purchase never recorded is acknowledged, not refused.
    @Test
    void anUnknownPurchaseIsIgnored() {
        listener.onPurchaseDisputeClosed("evt_c", "pi_other", "won");

        verify(purchases, never()).findByPaymentIntentId("pi_other_missing");
        assertThat(row.getDisputeStatus()).isEqualTo(DisputeStatus.OPEN);
    }
}
