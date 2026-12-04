package xyz.tcheeric.payment.adapter.test.integration.repository;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.test.integration.BasePostgresIT;

import static org.assertj.core.api.Assertions.assertThat;

class StripePurchaseVoucherLookupIT extends BasePostgresIT {

    private static final String VOUCHER_ID = "3f0c2a1e-9b7d-4c3a-8e2f-0123456789ab";

    @Autowired
    private StripePurchaseRepository stripePurchaseRepository;

    @BeforeEach
    void cleanUp() {
        stripePurchaseRepository.deleteAll();
    }

    // Two purchases sharing a voucher id answer the newer one, as the console's by-voucher read relies on.
    @Test
    void findFirstByVoucherId_answersTheNewerOfTwoRows() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        stripePurchaseRepository.save(purchase("older", now.minus(1, ChronoUnit.HOURS)));
        stripePurchaseRepository.save(purchase("newer", now));

        StripePurchase found = stripePurchaseRepository.findFirstByVoucherIdOrderByCreatedAtDesc(VOUCHER_ID)
                .orElseThrow();

        assertThat(found.getPaymentIntentId()).isEqualTo("pi_newer");
    }

    // An unknown voucher id answers empty.
    @Test
    void findFirstByVoucherId_answersEmptyForAnUnknownVoucher() {
        stripePurchaseRepository.save(purchase("only", Instant.now()));

        assertThat(stripePurchaseRepository.findFirstByVoucherIdOrderByCreatedAtDesc("no-such-voucher")).isEmpty();
    }

    private static StripePurchase purchase(String suffix, Instant createdAt) {
        StripePurchase purchase = new StripePurchase();
        purchase.setEventId("evt_" + suffix);
        purchase.setCheckoutSessionId("cs_" + suffix);
        purchase.setPaymentIntentId("pi_" + suffix);
        purchase.setConnectedAccountId("acct_test");
        purchase.setAmountMinor(1000L);
        purchase.setCurrency("eur");
        purchase.setStatus(StripePurchase.Status.DISCHARGED);
        purchase.setVoucherId(VOUCHER_ID);
        purchase.setCreatedAt(createdAt);
        purchase.setUpdatedAt(createdAt);
        return purchase;
    }
}
