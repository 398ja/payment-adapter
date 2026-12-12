package xyz.tcheeric.payment.adapter.stripe.webhook.spi;

import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DisputeClosureTest {

    // Every status Stripe documents for a dispute maps to an explicit outcome (#364).
    @Test
    void mapsEveryKnownStripeStatus() {
        Map<String, DisputeClosure> expected = Map.of(
                "won", DisputeClosure.RESTORED,
                "WON", DisputeClosure.RESTORED,
                "warning_closed", DisputeClosure.RESTORED,
                "lost", DisputeClosure.LOST,
                "warning_needs_response", DisputeClosure.STILL_OPEN,
                "warning_under_review", DisputeClosure.STILL_OPEN,
                "needs_response", DisputeClosure.STILL_OPEN,
                "under_review", DisputeClosure.STILL_OPEN);

        expected.forEach((status, closure) ->
                assertThat(DisputeClosure.ofStripeStatus(status)).as(status).isEqualTo(closure));
    }

    // A status Stripe adds later, or none at all, is unknown so the caller fails closed.
    @Test
    void anythingElseIsUnknown() {
        assertThat(DisputeClosure.ofStripeStatus(null)).isEqualTo(DisputeClosure.UNKNOWN);
        Arrays.asList("", "  ", "prevented", "charge_refunded").forEach(status ->
                assertThat(DisputeClosure.ofStripeStatus(status)).as(status).isEqualTo(DisputeClosure.UNKNOWN));
    }
}
