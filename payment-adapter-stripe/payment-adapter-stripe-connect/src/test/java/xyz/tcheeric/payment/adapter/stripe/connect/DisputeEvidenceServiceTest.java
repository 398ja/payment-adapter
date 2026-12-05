package xyz.tcheeric.payment.adapter.stripe.connect;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.ConnectedStripeAccount;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripeChargeAuthentication;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripeChargeAuthenticationRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.connect.model.DisputeEvidencePack;
import xyz.tcheeric.payment.adapter.stripe.connect.model.DisputeEvidencePack.Section;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * payment-adapter#353: the evidence pack is built from recorded facts only, ordered by the dispute
 * reason, never leaks another stall's purchase, and names what it cannot include.
 */
class DisputeEvidenceServiceTest {

    private static final String STALL = "a".repeat(64);
    private static final String ACCOUNT = "acct_stall";
    private static final String PI = "pi_3Dispute";
    private static final Instant PAID = Instant.parse("2026-11-01T10:00:00Z");
    private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");

    private final ConnectedStripeAccountRepository accounts = mock(ConnectedStripeAccountRepository.class);
    private final StripePurchaseRepository purchases = mock(StripePurchaseRepository.class);
    private final StripeChargeAuthenticationRepository authentications = mock(StripeChargeAuthenticationRepository.class);
    private DisputeEvidenceService service;
    private StripePurchase row;

    @BeforeEach
    void setUp() {
        ConnectedStripeAccount account = new ConnectedStripeAccount();
        account.setMerchantPubkey(STALL);
        account.setStripeAccountId(ACCOUNT);
        when(accounts.findByMerchantPubkey(STALL)).thenReturn(Optional.of(account));
        row = new StripePurchase();
        row.setPaymentIntentId(PI);
        row.setConnectedAccountId(ACCOUNT);
        row.setAmountMinor(2500L);
        row.setCurrency("gbp");
        row.setCreatedAt(PAID);
        row.setVoucherId("v-123");
        row.setRecipientPubkey("b".repeat(64));
        row.setStatus(StripePurchase.Status.DISCHARGED);
        row.setDisputed(true);
        row.setDisputeStatus(StripePurchase.DisputeStatus.OPEN);
        row.setDisputeId("dp_1");
        row.setDisputeReason("fraudulent");
        row.setDisputeEvidenceDueBy(Instant.parse("2026-12-10T23:59:59Z"));
        row.setBuyerEmail("buyer@example.invalid");
        when(purchases.findByPaymentIntentId(PI)).thenReturn(Optional.of(row));
        when(authentications.findById(PI)).thenReturn(Optional.empty());
        service = new DisputeEvidenceService(accounts, purchases, authentications, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static List<String> fields(DisputeEvidencePack pack) {
        return pack.sections().stream().map(Section::stripeField).toList();
    }

    private static String text(DisputeEvidencePack pack, String field) {
        return pack.sections().stream().filter(s -> s.stripeField().equals(field)).findFirst().orElseThrow().text();
    }

    private void authenticated() {
        StripeChargeAuthentication a = new StripeChargeAuthentication();
        a.setPaymentIntentId(PI);
        a.setChargeId("ch_1");
        a.setThreeDSecureResult("authenticated");
        a.setThreeDSecureVersion("2.2.0");
        a.setAuthenticationFlow("challenge");
        a.setCardBrand("visa");
        a.setCardLast4("3184");
        a.setRecordedAt(PAID.plusSeconds(5));
        when(authentications.findById(PI)).thenReturn(Optional.of(a));
    }

    // fraudulent: 3DS first, then the recipient key, then the email.
    @Test
    void aFraudDisputeLeadsWithAuthentication() {
        authenticated();

        DisputeEvidencePack pack = service.prepare(STALL, PI).orElseThrow();

        assertThat(fields(pack)).startsWith("uncategorized_text", "access_activity_log", "customer_email_address");
        assertThat(text(pack, "uncategorized_text")).contains("visa ending 3184", "3D Secure 2.2.0 (challenge)",
                "liability to the card issuer", "GBP 25.00");
        // An app purchase: the buyer's own key in full, as the owner asked (npub, then hex).
        assertThat(text(pack, "access_activity_log")).contains("(hex " + "b".repeat(64) + ")");
        assertThat(pack.reason()).isEqualTo("fraudulent");
        assertThat(pack.disputeId()).isEqualTo("dp_1");
        assertThat(pack.overdue()).isFalse();
        assertThat(pack.plainText()).contains("Respond in your Stripe dashboard by 10 Dec 2026", "## Payment, card");
        // Only Stripe TEXT evidence fields: receipt and refund_policy are file uploads.
        assertThat(fields(pack)).doesNotContain("receipt", "refund_policy");
    }

    // The issue time stamped at discharge is the delivery proof.
    @Test
    void showsWhenTheVoucherWasIssued() {
        StripePurchase fresh = new StripePurchase();
        fresh.setVoucherId("v-9");
        assertThat(fresh.getVoucherIssuedAt()).isNotNull();
        Instant first = fresh.getVoucherIssuedAt();
        fresh.setVoucherId("v-10");
        assertThat(fresh.getVoucherIssuedAt()).isEqualTo(first);

        row.setVoucherIssuedAt(Instant.parse("2026-11-01T10:02:00Z"));
        DisputeEvidencePack pack = service.prepare(STALL, PI).orElseThrow();
        assertThat(text(pack, "access_activity_log")).contains("issued on 1 Nov 2026, 10:02 UTC");
        assertThat(text(pack, "uncategorized_text")).contains("1 Nov 2026, 10:02 UTC: voucher v-123 issued");
    }

    // product_not_received: delivery and use first.
    @Test
    void aNotReceivedDisputeLeadsWithDelivery() {
        row.setDisputeReason("product_not_received");
        row.setGiftOutcome(StripePurchase.GiftOutcome.PARTLY_USED);
        row.setGiftRemainingMinor(1000L);
        row.setGiftOutcomeAt(Instant.parse("2026-11-03T09:30:00Z"));

        DisputeEvidencePack pack = service.prepare(STALL, PI).orElseThrow();

        assertThat(fields(pack)).startsWith("access_activity_log", "service_date");
        assertThat(text(pack, "access_activity_log")).contains("spent part of it, leaving GBP 10.00", "3 Nov 2026");
        assertThat(text(pack, "service_date")).isEqualTo("2026-11-01");
    }

    // product_unacceptable, unrecognized and anything else: what was sold and the amount first.
    @Test
    void otherReasonsLeadWithTheProductAndAmount() {
        for (String reason : new String[] {"product_unacceptable", "unrecognized", "general", null}) {
            row.setDisputeReason(reason);
            DisputeEvidencePack pack = service.prepare(STALL, PI).orElseThrow();
            assertThat(fields(pack)).startsWith("product_description", "uncategorized_text", "refund_policy_disclosure");
            assertThat(text(pack, "product_description")).contains("The value issued equals the amount paid: GBP 25.00");
        }
    }

    // Missing data is named, never guessed: no 3DS record, a scrubbed email, nothing issued.
    @Test
    void namesWhatItCannotInclude() {
        row.setBuyerEmail(null);
        row.setScrubbedAt(Instant.parse("2026-11-20T00:00:00Z"));
        row.setVoucherId(null);
        row.setRecipientPubkey(null);

        DisputeEvidencePack pack = service.prepare(STALL, PI).orElseThrow();
        assertThat(pack.buyerPubkey()).isNull();

        assertThat(fields(pack)).doesNotContain("customer_email_address");
        assertThat(pack.gaps()).anyMatch(g -> g.contains("deleted on 2026-11-20"))
                .anyMatch(g -> g.contains("No card authentication record"))
                .anyMatch(g -> g.contains("Nothing was delivered yet"))
                .anyMatch(g -> g.contains("voucher terms"))
                .anyMatch(g -> g.contains("wallet's records of those payments are added"))
                .noneMatch(g -> g.contains("not held"));
        assertThat(pack.plainText()).contains("## Not included, add it yourself");
        assertThat(pack.plainText()).doesNotContain("buyer@example.invalid");
    }

    // 3DS that did not shift liability is stated as it is, never as protection.
    @Test
    void anUnauthenticatedChargeSaysSo() {
        StripeChargeAuthentication a = new StripeChargeAuthentication();
        a.setPaymentIntentId(PI);
        a.setChargeId("ch_1");
        when(authentications.findById(PI)).thenReturn(Optional.of(a));

        assertThat(text(service.prepare(STALL, PI).orElseThrow(), "uncategorized_text"))
                .contains("3D Secure did not run").doesNotContain("liability");
    }

    // Another stall's purchase, an unknown stall, or not a pi_: indistinguishable from none.
    @Test
    void neverAnswersForAnotherStall() {
        row.setConnectedAccountId("acct_other");
        assertThat(service.prepare(STALL, PI)).isEmpty();
        assertThat(service.prepare("c".repeat(64), PI)).isEmpty();
        assertThat(service.prepare(STALL, "ch_1")).isEmpty();
    }

    // Past the deadline the pack still answers, and says so.
    @Test
    void marksAnOverdueDispute() {
        row.setDisputeEvidenceDueBy(NOW.minusSeconds(1));
        assertThat(service.prepare(STALL, PI).orElseThrow().overdue()).isTrue();
    }

    // Zero-decimal currencies are not divided by a hundred.
    @Test
    void formatsMoneyByTheCurrencysOwnMinorUnit() {
        assertThat(DisputeEvidenceService.money(2500L, "gbp")).isEqualTo("GBP 25.00");
        assertThat(DisputeEvidenceService.money(2500L, "jpy")).isEqualTo("JPY 2500");
        assertThat(DisputeEvidenceService.money(null, "gbp")).isEqualTo("an unrecorded amount");
    }

    // An app purchase holds no email: the one the buyer gave Stripe is read from the stall's own account.
    @Test
    void anAppPurchaseTakesTheBuyersEmailFromStripeWithoutStoringIt() {
        StripeConnectClient stripe = org.mockito.Mockito.mock(StripeConnectClient.class);
        when(stripe.paymentEmail(ACCOUNT, PI)).thenReturn(Optional.of("payer@example.invalid"));
        DisputeEvidenceService withStripe = new DisputeEvidenceService(accounts, purchases, authentications,
                Clock.fixed(NOW, ZoneOffset.UTC), stripe);
        row.setBuyerEmail(null);

        DisputeEvidencePack pack = withStripe.prepare(STALL, PI).orElseThrow();

        assertThat(text(pack, "customer_email_address")).isEqualTo("payer@example.invalid");
        assertThat(row.getBuyerEmail()).isNull();
        org.mockito.Mockito.verify(purchases, org.mockito.Mockito.never()).save(org.mockito.ArgumentMatchers.any());
    }

    // Imani's own copy (a gift sender's email) wins, and Stripe is not asked.
    @Test
    void aStoredEmailIsUsedWithoutAskingStripe() {
        StripeConnectClient stripe = org.mockito.Mockito.mock(StripeConnectClient.class);
        DisputeEvidenceService withStripe = new DisputeEvidenceService(accounts, purchases, authentications,
                Clock.fixed(NOW, ZoneOffset.UTC), stripe);

        assertThat(text(withStripe.prepare(STALL, PI).orElseThrow(), "customer_email_address"))
                .isEqualTo("buyer@example.invalid");
        org.mockito.Mockito.verifyNoInteractions(stripe);
    }

    // Retention deleted Imani's copy, Stripe still has one: it is used. Neither: the gap says where to look.
    @Test
    void aScrubbedEmailFallsBackToStripeAndNoEmailIsNamedAsAGap() {
        StripeConnectClient stripe = org.mockito.Mockito.mock(StripeConnectClient.class);
        DisputeEvidenceService withStripe = new DisputeEvidenceService(accounts, purchases, authentications,
                Clock.fixed(NOW, ZoneOffset.UTC), stripe);
        row.setBuyerEmail(null);
        row.setScrubbedAt(Instant.parse("2026-11-20T00:00:00Z"));
        when(stripe.paymentEmail(ACCOUNT, PI)).thenReturn(Optional.of("payer@example.invalid"));
        assertThat(text(withStripe.prepare(STALL, PI).orElseThrow(), "customer_email_address"))
                .isEqualTo("payer@example.invalid");

        row.setScrubbedAt(null);
        when(stripe.paymentEmail(ACCOUNT, PI)).thenReturn(Optional.empty());
        DisputeEvidencePack none = withStripe.prepare(STALL, PI).orElseThrow();
        assertThat(fields(none)).doesNotContain("customer_email_address");
        assertThat(none.gaps()).anyMatch(g -> g.contains("No buyer email was found"));
    }

    // An app purchase names the buyer's own wallet key as an npub, and the NIP-05 name merchant-service found.
    @Test
    void anAppPurchaseNamesTheBuyersNpubAndNip05() {
        row.setRecipientPubkey("3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d");

        DisputeEvidencePack pack = service.prepare(STALL, PI, "ana@imani.casa").orElseThrow();

        assertThat(pack.buyerPubkey()).isEqualTo("3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d");
        assertThat(text(pack, "access_activity_log")).contains(
                "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
                        + " (hex 3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d)",
                ", NIP-05 name ana@imani.casa");
        // A malformed name is dropped, the key stays.
        assertThat(text(service.prepare(STALL, PI, "Ana <x>@imani.casa").orElseThrow(), "access_activity_log"))
                .contains("npub180cvv").doesNotContain("NIP-05");
    }

    // A gift's recipient is someone else: no buyer key, so no npub and no NIP-05.
    @Test
    void aGiftNamesNoBuyerIdentity() {
        row.setDeliveryKind("handle");

        DisputeEvidencePack pack = service.prepare(STALL, PI, "ana@imani.casa").orElseThrow();

        assertThat(pack.buyerPubkey()).isNull();
        assertThat(text(pack, "access_activity_log")).doesNotContain("npub1", "NIP-05")
                .contains("bbbbbbbb…bbbb").doesNotContain("b".repeat(20));
    }

    // Works without the authentication repository (a deployment without #352's table wired).
    @Test
    void worksWithoutTheAuthenticationRepository() {
        DisputeEvidenceService bare = new DisputeEvidenceService(accounts, purchases, null,
                Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(bare.prepare(STALL, PI)).isPresent();
    }
}
