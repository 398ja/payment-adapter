package xyz.tcheeric.payment.adapter.stripe.webhook.reconcile;

import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import xyz.tcheeric.payment.adapter.stripe.webhook.purchase.RecordingPurchaseListener;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.WarningClosedDisputeFixup.Mode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** payment-adapter#364 fix-up: dry run first, apply restores only warning_closed/won rows, idempotent. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WarningClosedDisputeFixupTest {

    @Mock private StripePurchaseRepository purchases;
    @Mock private ConnectedStripeAccountRepository accounts;

    private final Map<String, String> liveStatus = Map.of("pi_inquiry", "warning_closed", "pi_lost", "lost");
    private StripePurchase inquiry;
    private StripePurchase reallyLost;
    private StripePurchase unreadable;
    private WarningClosedDisputeFixup fixup;

    @BeforeEach
    void setUp() {
        inquiry = lostRow("pi_inquiry");
        reallyLost = lostRow("pi_lost");
        unreadable = lostRow("pi_down");
        List<StripePurchase> rows = List.of(inquiry, reallyLost, unreadable);
        when(purchases.findByDisputeStatusOrderByCreatedAtAsc(DisputeStatus.LOST)).thenAnswer(i ->
                rows.stream().filter(r -> r.getDisputeStatus() == DisputeStatus.LOST).toList());
        rows.forEach(r -> when(purchases.findByPaymentIntentId(r.getPaymentIntentId())).thenReturn(Optional.of(r)));
        when(purchases.save(any())).thenAnswer(i -> i.getArgument(0));
        DisputeStatusSource source = (account, pi) -> {
            if ("pi_down".equals(pi)) {
                throw new StripeReconcileException("down", null, false);
            }
            return Optional.ofNullable(liveStatus.get(pi));
        };
        fixup = new WarningClosedDisputeFixup(purchases, source, new RecordingPurchaseListener(purchases, accounts));
    }

    private static StripePurchase lostRow(String pi) {
        StripePurchase row = new StripePurchase();
        row.setEventId("evt_" + pi);
        row.setPaymentIntentId(pi);
        row.setConnectedAccountId("acct_1");
        row.setAmountMinor(500L);
        row.setDisputed(true);
        row.setDisputeStatus(DisputeStatus.LOST);
        return row;
    }

    // A dry run reports the warning_closed row and changes nothing.
    @Test
    void aDryRunReportsAndChangesNothing() {
        WarningClosedDisputeFixup.Report report = fixup.run(Mode.DRY_RUN);

        assertThat(report.examined()).isEqualTo(3);
        assertThat(report.restorable()).extracting(WarningClosedDisputeFixup.Candidate::paymentIntentId)
                .containsExactly("pi_inquiry");
        assertThat(report.unreadable()).containsExactly("pi_down");
        assertThat(inquiry.isDisputed()).isTrue();
        verify(purchases, never()).save(any());
    }

    // Apply restores only the warning_closed row; a real loss and an unreadable row stay blocked.
    @Test
    void applyRestoresOnlyTheInquiry() {
        fixup.run(Mode.APPLY);

        assertThat(inquiry.isDisputed()).isFalse();
        assertThat(inquiry.getDisputeStatus()).isEqualTo(DisputeStatus.WON);
        assertThat(reallyLost.isDisputed()).isTrue();
        assertThat(unreadable.isDisputed()).isTrue();
    }

    // Running apply twice restores nothing new the second time.
    @Test
    void applyIsIdempotent() {
        fixup.run(Mode.APPLY);
        WarningClosedDisputeFixup.Report second = fixup.run(Mode.APPLY);

        assertThat(second.examined()).isEqualTo(2);
        assertThat(second.restorable()).isEmpty();
    }

    // The mode property accepts dry-run and apply only.
    @Test
    void theModeIsParsedStrictly() {
        assertThat(WarningClosedDisputeFixupConfiguration.parseMode("dry-run")).isEqualTo(Mode.DRY_RUN);
        assertThat(WarningClosedDisputeFixupConfiguration.parseMode(" APPLY ")).isEqualTo(Mode.APPLY);
        assertThatThrownBy(() -> WarningClosedDisputeFixupConfiguration.parseMode("yes"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
