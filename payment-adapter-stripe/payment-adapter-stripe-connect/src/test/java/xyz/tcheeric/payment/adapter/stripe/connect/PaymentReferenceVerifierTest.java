package xyz.tcheeric.payment.adapter.stripe.connect;

import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.ConnectedStripeAccount;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentReferenceVerifierTest {

    private static final String STALL = "a".repeat(64);
    private static final String ACCOUNT = "acct_stall";
    private static final String PI = "pi_3PqRsTuVwXyZ";

    private final ConnectedStripeAccountRepository accounts = mock(ConnectedStripeAccountRepository.class);
    private final StripePurchaseRepository purchases = mock(StripePurchaseRepository.class);
    private final StripeConnectClient stripe = mock(StripeConnectClient.class);
    private PaymentReferenceVerifier verifier;

    @BeforeEach
    void setUp() {
        ConnectedStripeAccount account = new ConnectedStripeAccount();
        account.setMerchantPubkey(STALL);
        account.setStripeAccountId(ACCOUNT);
        when(accounts.findByMerchantPubkey(STALL)).thenReturn(Optional.of(account));
        verifier = new PaymentReferenceVerifier(accounts, purchases, stripe);
    }

    private void stripeSays(String status, long amount, String currency) {
        when(stripe.retrievePaymentIntent(ACCOUNT, PI))
                .thenReturn(Optional.of(new PaymentIntentSnapshot(PI, status, amount, currency, false)));
    }

    private StripePurchase purchaseRow(String account, long amount, String currency) {
        StripePurchase row = new StripePurchase();
        row.setPaymentIntentId(PI);
        row.setConnectedAccountId(account);
        row.setAmountMinor(amount);
        row.setCurrency(currency);
        when(purchases.findByPaymentIntentId(PI)).thenReturn(Optional.of(row));
        return row;
    }

    @Test
    void succeededOnTheStallsAccountAndMatchingTheRowIsVerified() {
        stripeSays("succeeded", 1500, "usd");
        purchaseRow(ACCOUNT, 1500, "USD");

        var answer = verifier.verify(STALL, PI);

        assertThat(answer.result()).isEqualTo("verified");
        assertThat(answer.amountMinor()).isEqualTo(1500);
        assertThat(answer.currency()).isEqualTo("usd");
    }

    @Test
    void readsWithTheStallsOwnAccountNeverAnotherOne() {
        stripeSays("succeeded", 1500, "usd");
        purchaseRow(ACCOUNT, 1500, "usd");
        verifier.verify(STALL, PI);
        verify(stripe).retrievePaymentIntent(ACCOUNT, PI);
    }

    @Test
    void absentFromTheStallsAccountIsNotFound() {
        when(stripe.retrievePaymentIntent(ACCOUNT, PI)).thenReturn(Optional.empty());
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("not_found");
    }

    @Test
    void amountDifferentFromThePurchaseIsAMismatch() {
        stripeSays("succeeded", 1500, "usd");
        purchaseRow(ACCOUNT, 9900, "usd");
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("mismatch");
    }

    @Test
    void currencyDifferentFromThePurchaseIsAMismatch() {
        stripeSays("succeeded", 1500, "eur");
        purchaseRow(ACCOUNT, 1500, "usd");
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("mismatch");
    }

    @Test
    void purchaseRecordedForAnotherAccountIsAMismatch() {
        stripeSays("succeeded", 1500, "usd");
        purchaseRow("acct_other", 1500, "usd");
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("mismatch");
    }

    @Test
    void aPaymentNoPurchaseNamesIsAMismatch() {
        stripeSays("succeeded", 1500, "usd");
        when(purchases.findByPaymentIntentId(PI)).thenReturn(Optional.empty());
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("mismatch");
    }

    @Test
    void notYetSucceededIsNotVerifiedAndNotCached() {
        stripeSays("processing", 1500, "usd");
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("not_succeeded");
        verifier.verify(STALL, PI);
        verify(stripe, times(2)).retrievePaymentIntent(ACCOUNT, PI);
    }

    @Test
    void aVerdictIsCachedBecauseASucceededPaymentDoesNotChange() {
        stripeSays("succeeded", 1500, "usd");
        purchaseRow(ACCOUNT, 1500, "usd");
        verifier.verify(STALL, PI);
        verifier.verify(STALL, PI);
        verify(stripe, times(1)).retrievePaymentIntent(ACCOUNT, PI);
    }

    @Test
    void aStallWithoutAConnectedAccountIsNotConnected() {
        when(accounts.findByMerchantPubkey("b".repeat(64))).thenReturn(Optional.empty());
        assertThat(verifier.verify("b".repeat(64), PI).result()).isEqualTo("not_connected");
        verify(stripe, never()).retrievePaymentIntent(anyString(), anyString());
    }

    @Test
    void somethingThatIsNotAPaymentIntentIdNeverReachesStripe() {
        assertThat(verifier.verify(STALL, "ch_123").result()).isEqualTo("not_found");
        assertThat(verifier.verify(STALL, "pi_../../x").result()).isEqualTo("not_found");
        verify(stripe, never()).retrievePaymentIntent(anyString(), anyString());
    }

    @Test
    void unreachableStripeIsAnErrorNotAVerdictAndIsNotCached() {
        when(stripe.retrievePaymentIntent(ACCOUNT, PI))
                .thenThrow(StripeConnectException.apiError("down", null));
        assertThatThrownBy(() -> verifier.verify(STALL, PI)).isInstanceOf(StripeConnectException.class);
        assertThatThrownBy(() -> verifier.verify(STALL, PI)).isInstanceOf(StripeConnectException.class);
        verify(stripe, times(2)).retrievePaymentIntent(ACCOUNT, PI);
    }

    @Test
    void aRefundedPaymentIsRefundedNotVerified() {
        stripeSays("succeeded", 1500, "usd");
        purchaseRow(ACCOUNT, 1500, "usd").setRefundedAmountMinor(500L);
        var answer = verifier.verify(STALL, PI);
        assertThat(answer.result()).isEqualTo("refunded");
        assertThat(answer.refundedMinor()).isEqualTo(500L);
    }

    @Test
    void aDisputedPaymentIsDisputedEvenWhenAlsoRefunded() {
        stripeSays("succeeded", 1500, "usd");
        StripePurchase row = purchaseRow(ACCOUNT, 1500, "usd");
        row.setDisputed(true);
        row.setRefundedAmountMinor(1500L);
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("disputed");
    }

    @Test
    void aMismatchWinsOverARefund() {
        stripeSays("succeeded", 1500, "usd");
        purchaseRow(ACCOUNT, 9900, "usd").setRefundedAmountMinor(500L);
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("mismatch");
    }

    @Test
    void livemodeDifferentFromThePurchaseIsAMismatch() {
        stripeSays("succeeded", 1500, "usd");
        purchaseRow(ACCOUNT, 1500, "usd").setLivemode(true);
        var answer = verifier.verify(STALL, PI);
        assertThat(answer.result()).isEqualTo("mismatch");
        assertThat(answer.detail()).contains("test mode");
    }

    @Test
    void aCachedVerifiedDoesNotHideALaterRefundOrDispute() {
        stripeSays("succeeded", 1500, "usd");
        StripePurchase row = purchaseRow(ACCOUNT, 1500, "usd");
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("verified");
        row.setRefundedAmountMinor(1500L);
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("refunded");
        row.setDisputed(true);
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("disputed");
        verify(stripe, times(1)).retrievePaymentIntent(ACCOUNT, PI);
        verify(purchases, times(3)).findByPaymentIntentId(PI);
    }

    // #351: an open early fraud warning makes a matching payment at_risk, never verified.
    @Test
    void anOpenFraudWarningIsAtRisk() {
        stripeSays("succeeded", 1500, "usd");
        StripePurchase row = purchaseRow(ACCOUNT, 1500, "usd");
        row.setCreatedAt(java.time.Instant.parse("2026-12-01T00:00:00Z"));
        row.setFraudWarningAt(java.time.Instant.parse("2026-12-02T00:00:00Z"));
        verifier.withClock(java.time.Clock.fixed(java.time.Instant.parse("2026-12-04T00:00:00Z"),
                java.time.ZoneOffset.UTC));

        var answer = verifier.verify(STALL, PI);

        assertThat(answer.result()).isEqualTo("at_risk");
        assertThat(answer.amountMinor()).isEqualTo(1500);
    }

    // #351: a person cleared the warning (resolve), so the voucher verifies again.
    @Test
    void aClearedFraudWarningIsVerified() {
        stripeSays("succeeded", 1500, "usd");
        StripePurchase row = purchaseRow(ACCOUNT, 1500, "usd");
        row.setFraudWarningAt(java.time.Instant.now());
        row.setFraudWarningClearedAt(java.time.Instant.now());

        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("verified");
    }

    // #351: past the 120-day dispute window the warning can no longer become a chargeback.
    @Test
    void aWarningPastTheDisputeWindowIsVerified() {
        stripeSays("succeeded", 1500, "usd");
        StripePurchase row = purchaseRow(ACCOUNT, 1500, "usd");
        row.setCreatedAt(java.time.Instant.parse("2026-01-01T00:00:00Z"));
        row.setFraudWarningAt(java.time.Instant.parse("2026-01-05T00:00:00Z"));
        verifier.withClock(java.time.Clock.fixed(java.time.Instant.parse("2026-12-04T00:00:00Z"),
                java.time.ZoneOffset.UTC));

        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("verified");
    }

    // #351: refunded and disputed are stronger facts and win over a warning.
    @Test
    void refundAndDisputeOutrankAWarning() {
        stripeSays("succeeded", 1500, "usd");
        StripePurchase row = purchaseRow(ACCOUNT, 1500, "usd");
        row.setFraudWarningAt(java.time.Instant.now());
        row.setRefundedAmountMinor(1500L);
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("refunded");
        row.setDisputed(true);
        assertThat(verifier.verify(STALL, PI).result()).isEqualTo("disputed");
    }
}
