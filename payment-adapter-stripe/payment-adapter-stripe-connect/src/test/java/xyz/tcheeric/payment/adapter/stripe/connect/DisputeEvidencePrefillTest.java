package xyz.tcheeric.payment.adapter.stripe.connect;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.ConnectedStripeAccount;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripeChargeAuthenticationRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException;
import xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectExceptionCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * payment-adapter#353 flow step 5: the pack is staged on the stall's own dispute, unsubmitted, only
 * while it can still be answered, and never over evidence Stripe already holds.
 */
class DisputeEvidencePrefillTest {

    private static final String STALL = "a".repeat(64);
    private static final String ACCOUNT = "acct_stall";
    private static final String PI = "pi_3Prefill";
    private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");

    private final ConnectedStripeAccountRepository accounts = mock(ConnectedStripeAccountRepository.class);
    private final StripePurchaseRepository purchases = mock(StripePurchaseRepository.class);
    private final StripeConnectClient stripe = mock(StripeConnectClient.class);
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
        row.setCreatedAt(NOW.minusSeconds(86400 * 10));
        row.setVoucherId("v1");
        row.setDisputed(true);
        row.setDisputeStatus(StripePurchase.DisputeStatus.OPEN);
        row.setDisputeId("dp_1");
        row.setDisputeReason("fraudulent");
        row.setDisputeEvidenceDueBy(NOW.plusSeconds(86400 * 5));
        when(purchases.findByPaymentIntentId(PI)).thenReturn(Optional.of(row));
        service = new DisputeEvidenceService(accounts, purchases, mock(StripeChargeAuthenticationRepository.class),
                Clock.fixed(NOW, ZoneOffset.UTC), stripe);
    }

    @Test
    @SuppressWarnings("unchecked")
    void addsTheStallsOwnRedemptionsToTheActivityLogLabelledAsTheirs() {
        when(stripe.prefillDisputeEvidence(eq(ACCOUNT), eq("dp_1"), any())).thenReturn(List.of("access_activity_log"));
        var later = new DisputeEvidenceService.StallRedemption(NOW.minusSeconds(3600), "£10.00");
        var earlier = new DisputeEvidenceService.StallRedemption(NOW.minusSeconds(86400 * 2), "£15.00");

        service.prefill(STALL, PI, List.of(later, earlier));

        ArgumentCaptor<Map<String, String>> fields = ArgumentCaptor.forClass(Map.class);
        verify(stripe).prefillDisputeEvidence(eq(ACCOUNT), eq("dp_1"), fields.capture());
        String log = fields.getValue().get("access_activity_log");
        assertThat(log).contains("Voucher v1 was issued", "this business's own Imani wallet",
                "(its records, not the payment service's)");
        assertThat(log.indexOf("£15.00 spent at this business")).isLessThan(log.indexOf("£10.00 spent at this business"));
    }

    @Test
    void refusesRedemptionsThatCannotBeTrue() {
        var future = new DisputeEvidenceService.StallRedemption(NOW.plusSeconds(86400), "£1.00");
        var beforePayment = new DisputeEvidenceService.StallRedemption(NOW.minusSeconds(86400 * 20), "£1.00");
        var script = new DisputeEvidenceService.StallRedemption(NOW.minusSeconds(60), "<script>");
        var tooMany = java.util.Collections.nCopies(51, new DisputeEvidenceService.StallRedemption(NOW, "£1.00"));

        for (var bad : List.of(List.of(future), List.of(beforePayment), List.of(script), tooMany)) {
            assertThatThrownBy(() -> service.prefill(STALL, PI, bad)).isInstanceOfSatisfying(StripeConnectException.class,
                    e -> assertThat(e.getCode()).isEqualTo(
                            xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectExceptionCode.STALL_RECORDS_INVALID));
        }
        verify(stripe, org.mockito.Mockito.never()).prefillDisputeEvidence(any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void stagesEverySectionOnTheStallsOwnDispute() {
        when(stripe.prefillDisputeEvidence(eq(ACCOUNT), eq("dp_1"), any()))
                .thenReturn(List.of("uncategorized_text", "access_activity_log"));

        var result = service.prefill(STALL, PI).orElseThrow();

        ArgumentCaptor<Map<String, String>> fields = ArgumentCaptor.forClass(Map.class);
        verify(stripe).prefillDisputeEvidence(eq(ACCOUNT), eq("dp_1"), fields.capture());
        assertThat(fields.getValue().keySet()).startsWith("uncategorized_text", "access_activity_log")
                .doesNotContain("receipt", "refund_policy");
        assertThat(result.filled()).containsExactly("uncategorized_text", "access_activity_log");
        assertThat(result.kept()).contains("product_description").doesNotContain("uncategorized_text");
    }

    @Test
    void refusesAClosedDisputeAndAMissedDeadlineWithoutCallingStripe() {
        row.setDisputeStatus(StripePurchase.DisputeStatus.WON);
        assertThatThrownBy(() -> service.prefill(STALL, PI)).isInstanceOfSatisfying(StripeConnectException.class,
                e -> assertThat(e.getCode()).isEqualTo(StripeConnectExceptionCode.DISPUTE_NOT_OPEN));

        row.setDisputeStatus(StripePurchase.DisputeStatus.OPEN);
        row.setDisputeEvidenceDueBy(NOW.minusSeconds(1));
        assertThatThrownBy(() -> service.prefill(STALL, PI)).isInstanceOf(StripeConnectException.class);

        row.setDisputeEvidenceDueBy(NOW.plusSeconds(60));
        row.setDisputeId(null);
        assertThatThrownBy(() -> service.prefill(STALL, PI)).isInstanceOf(StripeConnectException.class);
        verify(stripe, never()).prefillDisputeEvidence(anyString(), anyString(), any());
    }

    @Test
    void anotherStallsPurchaseIsEmpty() {
        row.setConnectedAccountId("acct_other");
        assertThat(service.prefill(STALL, PI)).isEmpty();
        verify(stripe, never()).prefillDisputeEvidence(anyString(), anyString(), any());
    }

    // Only blank fields are written: what the stall typed in its dashboard survives.
    @Test
    void neverOverwritesEvidenceStripeAlreadyHolds() {
        com.stripe.model.Dispute.Evidence evidence = new com.stripe.model.Dispute.Evidence();
        evidence.setProductDescription("Written by the stall");
        evidence.setServiceDate("");
        Map<String, String> current = StripeSdkConnectClient.currentText(evidence);

        Map<String, Object> missing = StripeSdkConnectClient.missingEvidence(current, new java.util.LinkedHashMap<>(Map.of(
                "product_description", "ours", "service_date", "2026-11-01", "access_activity_log", "issued",
                "uncategorized_text", "  ", "receipt", "never a text field")));

        assertThat(missing).containsOnlyKeys("service_date", "access_activity_log");
        assertThat(StripeSdkConnectClient.missingEvidence(Map.of(), Map.of("service_date", "x"))).containsKey("service_date");
    }
}
