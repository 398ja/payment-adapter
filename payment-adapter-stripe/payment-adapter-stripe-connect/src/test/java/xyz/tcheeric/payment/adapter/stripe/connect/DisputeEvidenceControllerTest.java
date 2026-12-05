package xyz.tcheeric.payment.adapter.stripe.connect;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import xyz.tcheeric.payment.adapter.stripe.connect.config.StripeConnectProperties;
import xyz.tcheeric.payment.adapter.stripe.connect.model.DisputeEvidencePack;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** payment-adapter#353: the evidence endpoint's guards and its two forms. */
class DisputeEvidenceControllerTest {

    private static final String STALL = "a".repeat(64);
    private final DisputeEvidenceService service = mock(DisputeEvidenceService.class);
    private final StripeConnectProperties props = new StripeConnectProperties();
    private DisputeEvidenceController controller;

    @BeforeEach
    void setUp() {
        props.setEnabled(true);
        controller = new DisputeEvidenceController(service, props);
    }

    @Test
    void aMalformedPubkeyIsABadRequestAndNeverReadsAnything() {
        assertThatThrownBy(() -> controller.pack("A".repeat(64), "pi_1", null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("400");
        verify(service, never()).prepare(anyString(), anyString());
    }

    @Test
    void anotherStallsPurchaseIsNotFound() {
        when(service.prepare(STALL, "pi_1", null)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> controller.pack(STALL, "pi_1", null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
    }

    @Test
    void answersTheTextBlockAsADownload() {
        DisputeEvidencePack pack = new DisputeEvidencePack("pi_1", "dp_1", "fraudulent", "open", null, false,
                List.of(), "Dispute evidence for pi_1\n", List.of());
        when(service.prepare(STALL, "pi_1", null)).thenReturn(Optional.of(pack));
        when(service.prepare(STALL, "pi_1", "ana@imani.casa")).thenReturn(Optional.of(pack));

        ResponseEntity<String> text = controller.text(STALL, "pi_1", "ana@imani.casa");

        assertThat(text.getBody()).isEqualTo("Dispute evidence for pi_1\n");
        assertThat(text.getHeaders().getFirst("Content-Disposition")).contains("dispute-evidence-pi_1.txt");
        assertThat(controller.pack(STALL, "pi_1", null)).isSameAs(pack);
    }

    @Test
    void prefillAnswersWhatWasStagedAnd404sForAnotherStall() {
        var staged = new DisputeEvidenceService.PrefillResult("dp_1", List.of("uncategorized_text"), List.of());
        var records = new DisputeEvidenceService.PrefillRequest(List.of(
                new DisputeEvidenceService.StallRedemption(java.time.Instant.parse("2026-12-04T10:00:00Z"), "£15.00")));
        when(service.prefill(STALL, "pi_1", records.redemptions(), "ana@imani.casa")).thenReturn(Optional.of(staged));
        when(service.prefill(STALL, "pi_2", null, null)).thenReturn(Optional.empty());

        assertThat(controller.prefill(STALL, "pi_1", records, "ana@imani.casa")).isSameAs(staged);
        assertThatThrownBy(() -> controller.prefill(STALL, "pi_2", null, null)).hasMessageContaining("404");
        assertThatThrownBy(() -> controller.prefill("nope", "pi_1", null, null)).hasMessageContaining("400");
    }

    // Through Spring MVC with the real advice: a closed dispute is 409 with its code, never a 500.
    @Test
    void aClosedDisputeIsAConflictWithItsCodeOverHttp() throws Exception {
        when(service.prefill(STALL, "pi_1", null, null)).thenThrow(
                xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException.disputeNotOpen(
                        "The dispute is lost and no longer takes evidence."));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new StripeConnectExceptionHandler()).build();

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                        "/api/v1/stripe/connect/accounts/{pk}/payments/{pi}/dispute-evidence/prefill", STALL, "pi_1"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                        .value("DISPUTE_NOT_OPEN"));
    }

    @Test
    void theAdviceCoversThisController() {
        var advice = StripeConnectExceptionHandler.class
                .getAnnotation(org.springframework.web.bind.annotation.RestControllerAdvice.class);
        assertThat(advice.assignableTypes()).contains(DisputeEvidenceController.class);
    }

    @Test
    void isRefusedWhenConnectIsOff() {
        props.setEnabled(false);
        assertThatThrownBy(() -> controller.pack(STALL, "pi_1", null)).isInstanceOf(RuntimeException.class);
        verify(service, never()).prepare(anyString(), anyString());
    }
}
