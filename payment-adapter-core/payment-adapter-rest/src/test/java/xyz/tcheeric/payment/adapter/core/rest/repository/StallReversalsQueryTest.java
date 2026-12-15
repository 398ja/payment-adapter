package xyz.tcheeric.payment.adapter.core.rest.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;

/**
 * imani-wallet#817 review: a busy stall's reversal on an old sale must still be found. The query is by
 * reversal date over reversed rows only, not the latest 200 sales.
 */
@DataJpaTest
@EntityScan("xyz.tcheeric.payment.adapter.core.model.entity")
class StallReversalsQueryTest {

    static final String STALL = "a".repeat(64);
    static final Instant FAR = Instant.parse("9999-12-31T00:00:00Z");

    @Autowired private StripePurchaseRepository purchases;
    @Autowired private TestEntityManager em;

    private void sale(String voucher, Instant createdAt, Long refunded, boolean disputed, Instant reversedAt) {
        sale(STALL, voucher, createdAt, refunded, disputed, reversedAt);
    }

    private void sale(String stall, String voucher, Instant createdAt, Long refunded, boolean disputed, Instant reversedAt) {
        StripePurchase p = new StripePurchase();
        String id = UUID.randomUUID().toString();
        p.setEventId("evt_" + id);
        p.setCheckoutSessionId("cs_" + id);
        p.setPaymentRequestId(id);
        p.setConnectedAccountId("acct_1");
        p.setStallPubkey(stall);
        p.setAmountMinor(1000L);
        p.setCurrency("gbp");
        p.setStatus(StripePurchase.Status.ISSUED);
        p.setVoucherId(voucher);
        p.setRefundedAmountMinor(refunded);
        p.setDisputed(disputed);
        p.setReversedAt(reversedAt);
        p.setCreatedAt(createdAt);
        p.setUpdatedAt(createdAt);
        em.persist(p);
    }

    @Test
    void anOldSaleReversedRecentlyIsFoundPastTwoHundredNewerSales() {
        Instant old = Instant.parse("2026-01-01T00:00:00Z");
        sale("v-old", old, 400L, false, Instant.parse("2026-12-10T00:00:00Z"));
        for (int i = 0; i < 250; i++) {
            sale("v-new-" + i, Instant.parse("2026-12-01T00:00:00Z").plusSeconds(i), null, false, null);
        }
        sale("b".repeat(64), "v-other-stall", old, 100L, false, Instant.parse("2026-12-11T00:00:00Z"));
        em.flush();
        em.clear();

        List<StripePurchase> found = purchases.findReversedByStall(STALL, Instant.EPOCH, FAR);
        assertThat(found).extracting(StripePurchase::getVoucherId).containsExactly("v-old");
    }

    @Test
    void thePeriodIsOnTheReversalDateAndNewestComesFirst() {
        Instant sold = Instant.parse("2026-06-01T00:00:00Z");
        sale("v-nov", sold, 100L, false, Instant.parse("2026-11-30T23:59:59Z"));
        sale("v-dec1", sold, null, true, Instant.parse("2026-12-01T00:00:00Z"));
        sale("v-dec5", sold, 100L, false, Instant.parse("2026-12-05T12:00:00Z"));
        sale("v-dec6", sold, 100L, false, Instant.parse("2026-12-06T00:00:00Z"));
        em.flush();
        em.clear();

        List<StripePurchase> found = purchases.findReversedByStall(STALL,
                Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-12-06T00:00:00Z"));
        assertThat(found).extracting(StripePurchase::getVoucherId).containsExactly("v-dec5", "v-dec1");
    }
}
