package xyz.tcheeric.payment.adapter.test.integration.repository;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripeChargeAuthentication;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripeChargeAuthenticationRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.test.integration.BasePostgresIT;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * payment-adapter#351 and #352 against real Postgres, through Flyway V29: the fraud-warning columns
 * and the attention reason survive a round trip, and a charge's 3D Secure outcome is stored and
 * re-read by PaymentIntent (so a redelivered charge.succeeded updates the same row).
 */
class StripeFraudSignalsDbIT extends BasePostgresIT {

    @Autowired
    private StripePurchaseRepository purchases;

    @Autowired
    private StripeChargeAuthenticationRepository authentications;

    @BeforeEach
    void cleanUp() {
        purchases.deleteAll();
        authentications.deleteAll();
    }

    // V29's columns hold the warning, its type, the attention reason and the clearing time.
    @Test
    void aFraudWarningRoundTrips() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        StripePurchase row = purchase(now);
        row.setStatus(StripePurchase.Status.NEEDS_ATTENTION);
        row.setAttentionReason(StripePurchase.AttentionReason.FRAUD_WARNING_BEFORE_ISSUE);
        row.setFraudWarningAt(now);
        row.setFraudWarningType("made_with_stolen_card");
        purchases.save(row);

        StripePurchase read = purchases.findByPaymentIntentId("pi_fraud").orElseThrow();
        assertThat(read.getFraudWarningAt()).isEqualTo(now);
        assertThat(read.getFraudWarningType()).isEqualTo("made_with_stolen_card");
        assertThat(read.getAttentionReason()).isEqualTo(StripePurchase.AttentionReason.FRAUD_WARNING_BEFORE_ISSUE);
        assertThat(read.hasOpenFraudWarning(now)).isTrue();

        read.setFraudWarningClearedAt(now.plusSeconds(60));
        purchases.save(read);
        assertThat(purchases.findByPaymentIntentId("pi_fraud").orElseThrow().hasOpenFraudWarning(now)).isFalse();
    }

    // A purchase with no warning reads back with null columns: existing rows are untouched by V29.
    @Test
    void aPurchaseWithoutAWarningHasNone() {
        purchases.save(purchase(Instant.now()));

        StripePurchase read = purchases.findByPaymentIntentId("pi_fraud").orElseThrow();
        assertThat(read.getFraudWarningAt()).isNull();
        assertThat(read.hasOpenFraudWarning(Instant.now())).isFalse();
    }

    // The 3DS row is keyed by PaymentIntent: a second save replaces, never duplicates.
    @Test
    void aChargeAuthenticationIsKeyedByPaymentIntent() {
        authentications.save(authentication("attempt_acknowledged"));
        authentications.save(authentication("authenticated"));

        assertThat(authentications.count()).isEqualTo(1);
        StripeChargeAuthentication read = authentications.findById("pi_fraud").orElseThrow();
        assertThat(read.getThreeDSecureResult()).isEqualTo("authenticated");
        assertThat(read.getThreeDSecureVersion()).isEqualTo("2.2.0");
        assertThat(read.getConnectedAccountId()).isEqualTo("acct_test");
        assertThat(read.isLiabilityShifted()).isTrue();
    }

    private static StripeChargeAuthentication authentication(String result) {
        StripeChargeAuthentication row = new StripeChargeAuthentication();
        row.setPaymentIntentId("pi_fraud");
        row.setChargeId("ch_fraud");
        row.setConnectedAccountId("acct_test");
        row.setThreeDSecureResult(result);
        row.setThreeDSecureVersion("2.2.0");
        row.setAuthenticationFlow("challenge");
        row.setRecordedAt(Instant.now());
        return row;
    }

    private static StripePurchase purchase(Instant createdAt) {
        StripePurchase purchase = new StripePurchase();
        purchase.setEventId("evt_fraud");
        purchase.setCheckoutSessionId("cs_fraud");
        purchase.setPaymentIntentId("pi_fraud");
        purchase.setConnectedAccountId("acct_test");
        purchase.setAmountMinor(1000L);
        purchase.setCurrency("gbp");
        purchase.setStatus(StripePurchase.Status.OWED);
        purchase.setCreatedAt(createdAt);
        purchase.setUpdatedAt(createdAt);
        return purchase;
    }
}
