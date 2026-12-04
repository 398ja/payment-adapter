package xyz.tcheeric.payment.adapter.test.integration.repository;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.ConnectedStripeAccount;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripeChargeAuthentication;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripeChargeAuthenticationRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.connect.DisputeEvidenceService;
import xyz.tcheeric.payment.adapter.stripe.connect.model.DisputeEvidencePack;
import xyz.tcheeric.payment.adapter.test.integration.BasePostgresIT;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * payment-adapter#353 on real Postgres through Flyway V31: the dispute's id, reason and deadline and the
 * card's brand and last four survive a round trip, and the evidence pack is assembled from the real
 * repositories for the owning stall only.
 */
class DisputeEvidenceDbIT extends BasePostgresIT {

    private static final String STALL = "d".repeat(64);
    private static final String ACCOUNT = "acct_evidence_it";
    private static final String PI = "pi_evidence_it";

    @Autowired private StripePurchaseRepository purchases;
    @Autowired private StripeChargeAuthenticationRepository authentications;
    @Autowired private ConnectedStripeAccountRepository accounts;

    @BeforeEach
    void setUp() {
        purchases.deleteAll();
        authentications.deleteAll();
        accounts.findByMerchantPubkey(STALL).ifPresent(accounts::delete);
    }

    @Test
    void theDisputeAndCardDetailsRoundTripAndBuildThePack() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant due = now.plus(7, ChronoUnit.DAYS);
        accounts.save(account());
        StripePurchase row = purchase(now);
        row.setDisputed(true);
        row.setDisputeStatus(StripePurchase.DisputeStatus.OPEN);
        row.setDisputeId("dp_it");
        row.setDisputeReason("fraudulent");
        row.setDisputeEvidenceDueBy(due);
        purchases.save(row);
        StripeChargeAuthentication auth = new StripeChargeAuthentication();
        auth.setPaymentIntentId(PI);
        auth.setChargeId("ch_it");
        auth.setThreeDSecureResult("authenticated");
        auth.setCardBrand("mastercard");
        auth.setCardLast4("4444");
        auth.setRecordedAt(now);
        authentications.save(auth);

        StripePurchase read = purchases.findByPaymentIntentId(PI).orElseThrow();
        assertThat(read.getDisputeId()).isEqualTo("dp_it");
        assertThat(read.getDisputeReason()).isEqualTo("fraudulent");
        assertThat(read.getDisputeEvidenceDueBy()).isEqualTo(due);
        assertThat(authentications.findById(PI).orElseThrow().getCardLast4()).isEqualTo("4444");

        DisputeEvidenceService service = new DisputeEvidenceService(accounts, purchases, authentications,
                Clock.fixed(now, ZoneOffset.UTC));
        DisputeEvidencePack pack = service.prepare(STALL, PI).orElseThrow();
        assertThat(pack.sections().get(0).stripeField()).isEqualTo("uncategorized_text");
        assertThat(pack.sections().get(0).text()).contains("mastercard ending 4444", "liability");
        assertThat(pack.dueBy()).isEqualTo(due);
        assertThat(pack.overdue()).isFalse();

        assertThat(service.prepare("e".repeat(64), PI)).isEmpty();
    }

    private static ConnectedStripeAccount account() {
        ConnectedStripeAccount a = new ConnectedStripeAccount();
        a.setMerchantPubkey(STALL);
        a.setStripeAccountId(ACCOUNT);
        a.setCreatedAt(Instant.now());
        a.setUpdatedAt(Instant.now());
        return a;
    }

    private static StripePurchase purchase(Instant createdAt) {
        StripePurchase p = new StripePurchase();
        p.setEventId("evt_evidence_it");
        p.setCheckoutSessionId("cs_evidence_it");
        p.setPaymentIntentId(PI);
        p.setConnectedAccountId(ACCOUNT);
        p.setAmountMinor(2500L);
        p.setCurrency("gbp");
        p.setStatus(StripePurchase.Status.DISCHARGED);
        p.setVoucherId("v-evidence-it");
        p.setCreatedAt(createdAt);
        p.setUpdatedAt(createdAt);
        return p;
    }
}
