package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.gifting.Nip98Verifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * payment-adapter#363: the gateways' card-backing readiness probe. 200 only when the read token
 * is configured, the caller holds it and the purchase store answers; so a gateway reporting
 * "ready" proves its config and the live read path, without needing a real purchase ref.
 */
class PurchaseStateReadyProbeTest {

    final StripePurchaseRepository purchases = mock(StripePurchaseRepository.class);

    PurchaseStateController controller(String read, String console) {
        return new PurchaseStateController(purchases,
                new Nip98Verifier(Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC)),
                List.of("https://wallet.imani.casa"),
                new PurchaseStateController.Credentials(read, console, "issuer-token", "operator-token"));
    }

    @Test
    void readTokenAndStoreUpIs200() {
        when(purchases.findByPaymentIntentId(anyString())).thenReturn(Optional.empty());
        ResponseEntity<?> r = controller("read-token", "console-token").ready("Bearer read-token");
        assertEquals(200, r.getStatusCode().value());
        assertEquals(Map.of("ready", true), r.getBody());
    }

    @Test
    void wrongOrMissingTokenIs401AndNeverTouchesTheStore() {
        PurchaseStateController c = controller("read-token", "console-token");
        assertEquals(401, c.ready("Bearer nope").getStatusCode().value());
        assertEquals(401, c.ready(null).getStatusCode().value());
        // The console token is not the gateway's credential.
        assertEquals(401, c.ready("Bearer console-token").getStatusCode().value());
        // Nor is the issuer's.
        assertEquals(401, c.ready("Bearer issuer-token").getStatusCode().value());
        verify(purchases, never()).findByPaymentIntentId(anyString());
    }

    @Test
    void unconfiguredReadTokenIs503() {
        assertEquals(503, controller("", "console-token").ready("Bearer anything").getStatusCode().value());
        // A read token equal to the issuer's is refused as unconfigured, as on /ref.
        assertEquals(503, controller("issuer-token", "console-token").ready("Bearer issuer-token")
                .getStatusCode().value());
    }

    @Test
    void storeDownIs503() {
        when(purchases.findByPaymentIntentId(anyString())).thenThrow(new RuntimeException("db down"));
        ResponseEntity<?> r = controller("read-token", "console-token").ready("Bearer read-token");
        assertEquals(503, r.getStatusCode().value());
        assertEquals(false, ((Map<?, ?>) r.getBody()).get("ready"));
    }
}
