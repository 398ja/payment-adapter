package xyz.tcheeric.payment.adapter.stripe.connect;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import xyz.tcheeric.payment.adapter.stripe.connect.config.StripeConnectProperties;
import xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException;
import xyz.tcheeric.payment.adapter.stripe.connect.model.DisputeEvidencePack;

/**
 * The dispute evidence pack (payment-adapter#353), addressed like reference verification: by the
 * stall's pubkey, which merchant-service fills from the authenticated session, never the browser.
 * JSON by default; {@code .txt} answers the plain-text block alone, for copying or saving.
 */
@RestController
@RequestMapping("/api/v1/stripe/connect")
public class DisputeEvidenceController {

    private final DisputeEvidenceService evidence;
    private final StripeConnectProperties connectProperties;

    public DisputeEvidenceController(DisputeEvidenceService evidence, StripeConnectProperties connectProperties) {
        this.evidence = evidence;
        this.connectProperties = connectProperties;
    }

    @GetMapping(value = "/accounts/{merchantPubkey}/payments/{reference}/dispute-evidence",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public DisputeEvidencePack pack(@PathVariable String merchantPubkey, @PathVariable String reference,
            @org.springframework.web.bind.annotation.RequestParam(value = "buyer_nip05", required = false) String buyerNip05) {
        return find(merchantPubkey, reference, buyerNip05);
    }

    @GetMapping(value = "/accounts/{merchantPubkey}/payments/{reference}/dispute-evidence.txt",
            produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> text(@PathVariable String merchantPubkey, @PathVariable String reference,
            @org.springframework.web.bind.annotation.RequestParam(value = "buyer_nip05", required = false) String buyerNip05) {
        DisputeEvidencePack pack = find(merchantPubkey, reference, buyerNip05);
        return ResponseEntity.ok()
                .contentType(new MediaType(MediaType.TEXT_PLAIN, java.nio.charset.StandardCharsets.UTF_8))
                .header("Content-Disposition", "attachment; filename=\"dispute-evidence-" + reference + ".txt\"")
                .body(pack.plainText());
    }

    /**
     * #353 flow step 5: stage the pack on the stall's dispute, unsubmitted. The optional body carries the
     * redemptions the stall's own wallet recorded, added to {@code access_activity_log} as the stall's records.
     */
    @org.springframework.web.bind.annotation.PostMapping(
            value = "/accounts/{merchantPubkey}/payments/{reference}/dispute-evidence/prefill",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public DisputeEvidenceService.PrefillResult prefill(@PathVariable String merchantPubkey,
            @PathVariable String reference,
            @org.springframework.web.bind.annotation.RequestBody(required = false)
            DisputeEvidenceService.PrefillRequest body,
            @org.springframework.web.bind.annotation.RequestParam(value = "buyer_nip05", required = false) String buyerNip05) {
        guard(merchantPubkey);
        return evidence.prefill(merchantPubkey, reference, body == null ? null : body.redemptions(), buyerNip05)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such purchase for this stall"));
    }

    private void guard(String merchantPubkey) {
        if (!connectProperties.isEnabled()) {
            throw StripeConnectException.connectDisabled();
        }
        if (merchantPubkey == null || !merchantPubkey.matches("[0-9a-f]{64}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "merchant pubkey must be 64 lowercase hex");
        }
    }

    private DisputeEvidencePack find(String merchantPubkey, String reference, String buyerNip05) {
        guard(merchantPubkey);
        return evidence.prepare(merchantPubkey, reference, buyerNip05)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such purchase for this stall"));
    }
}
