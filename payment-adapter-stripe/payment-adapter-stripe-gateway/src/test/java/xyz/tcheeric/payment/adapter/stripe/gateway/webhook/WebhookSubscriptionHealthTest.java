package xyz.tcheeric.payment.adapter.stripe.gateway.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import xyz.tcheeric.payment.adapter.stripe.gateway.webhook.StripeWebhookEndpointReader.Subscription;
import xyz.tcheeric.payment.adapter.stripe.gateway.webhook.WebhookSubscriptionHealth.Enforcement;

/**
 * payment-adapter#362: an endpoint known to lose refund or dispute events fails readiness in prod
 * and only warns elsewhere. A Stripe outage proves nothing about the subscription, so it never does.
 */
class WebhookSubscriptionHealthTest {

    private static final Set<String> HANDLED = Set.of("charge.refunded", "charge.dispute.created",
            "charge.dispute.closed");

    private Subscription subscription = new Subscription("enabled", List.copyOf(HANDLED));
    private boolean stripeDown;

    private WebhookSubscriptionHealth health(String endpointId, Enforcement enforcement) {
        StripeWebhookEndpointReader reader = id -> {
            if (stripeDown) {
                throw new StripeWebhookEndpointException("Stripe unavailable", null);
            }
            return subscription;
        };
        WebhookSubscriptionCheck check = new WebhookSubscriptionCheck(
                List.of(new StripeWebhookEndpoint("payments", endpointId, HANDLED)), reader, null);
        check.checkAll();
        return new WebhookSubscriptionHealth(check, enforcement);
    }

    // A complete subscription is UP whatever the enforcement.
    @Test
    void aCompleteSubscriptionIsUp() {
        assertThat(health("we_1", Enforcement.FAIL).health().getStatus()).isEqualTo(Status.UP);
    }

    // Prod: an endpoint that does not deliver charge.dispute.created fails readiness and says why.
    @Test
    void aMissingDisputeEventFailsReadinessInProd() {
        subscription = new Subscription("enabled", List.of("charge.refunded", "charge.dispute.closed"));

        var result = health("we_1", Enforcement.FAIL).health();

        assertThat(result.getStatus()).isEqualTo(Status.DOWN);
        assertThat(result.getDetails().get("incomplete").toString()).contains("charge.dispute.created");
    }

    // Prod: a disabled endpoint delivers nothing, so it fails readiness too.
    @Test
    void aDisabledEndpointFailsReadinessInProd() {
        subscription = new Subscription("disabled", List.copyOf(HANDLED));

        assertThat(health("we_1", Enforcement.FAIL).health().getStatus()).isEqualTo(Status.DOWN);
    }

    // Prod: no endpoint id configured means the subscription is unverifiable, which fails readiness.
    @Test
    void aMissingEndpointIdFailsReadinessInProd() {
        assertThat(health("", Enforcement.FAIL).health().getStatus()).isEqualTo(Status.DOWN);
    }

    // Staging: the same incomplete subscription stays UP and lists the problem.
    @Test
    void anIncompleteSubscriptionOnlyWarnsOnStaging() {
        subscription = new Subscription("enabled", List.of("charge.refunded"));

        var result = health("we_1", Enforcement.WARN).health();

        assertThat(result.getStatus()).isEqualTo(Status.UP);
        assertThat(result.getDetails()).containsKey("incomplete");
    }

    // A Stripe outage during the check never fails readiness: it is an alert, not an outage.
    @Test
    void aStripeReadFailureDoesNotFailReadiness() {
        stripeDown = true;

        assertThat(health("we_1", Enforcement.FAIL).health().getStatus()).isEqualTo(Status.UP);
    }

    // The default follows stripe.environment: prod fails, anything else warns.
    @Test
    void theDefaultEnforcementFollowsTheEnvironment() {
        assertThat(Enforcement.forEnvironment("prod")).isEqualTo(Enforcement.FAIL);
        assertThat(Enforcement.forEnvironment("production")).isEqualTo(Enforcement.FAIL);
        assertThat(Enforcement.forEnvironment("staging")).isEqualTo(Enforcement.WARN);
        assertThat(Enforcement.forEnvironment(null)).isEqualTo(Enforcement.WARN);
    }
}
