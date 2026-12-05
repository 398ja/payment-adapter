package xyz.tcheeric.payment.adapter.stripe.connect;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException;
import xyz.tcheeric.payment.adapter.stripe.connect.model.StripeConnectErrorResponse;

// DisputeEvidenceController: without it a closed dispute's 409 DISPUTE_NOT_OPEN escaped as a 500 (#353,
// found on the local full-chain run, where merchant-service then answered 502).
@RestControllerAdvice(assignableTypes = {StripeConnectController.class, PaymentReferenceController.class,
        DisputeEvidenceController.class})
public class StripeConnectExceptionHandler {

    @ExceptionHandler(StripeConnectException.class)
    public ResponseEntity<StripeConnectErrorResponse> handleStripeConnectException(StripeConnectException e) {
        return ResponseEntity.status(e.getStatus())
                .body(new StripeConnectErrorResponse(e.getCode().name(), e.getMessage()));
    }
}
