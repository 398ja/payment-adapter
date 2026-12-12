package xyz.tcheeric.payment.adapter.stripe.gateway.webhook;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;

/**
 * Wires {@link WebhookSubscriptionCheck} (#286) over every {@link StripeWebhookEndpoint} the handler
 * modules contribute. Only with Stripe on: with it off there is no key to read with.
 */
@Configuration
@ConditionalOnProperty(prefix = "stripe", name = "enabled", havingValue = "true")
public class WebhookSubscriptionConfiguration {

    @Bean
    StripeWebhookEndpointReader stripeWebhookEndpointReader(StripeGatewayProperties properties) {
        return new StripeSdkWebhookEndpointReader(properties);
    }

    @Bean
    WebhookSubscriptionCheck webhookSubscriptionCheck(ObjectProvider<StripeWebhookEndpoint> endpoints,
            StripeWebhookEndpointReader reader, ObjectProvider<MeterRegistry> registry) {
        return new WebhookSubscriptionCheck(endpoints.orderedStream().toList(), reader, registry.getIfAvailable());
    }

    /**
     * Readiness on the subscription (#362). {@code stripe.webhook.subscription-check.enforcement}
     * ({@code FAIL} or {@code WARN}) overrides the default: FAIL when {@code stripe.environment} is
     * prod, WARN elsewhere. Bean name {@code stripeWebhookSubscriptionHealthIndicator}, health key
     * {@code stripeWebhookSubscription}.
     */
    @Bean
    WebhookSubscriptionHealth stripeWebhookSubscriptionHealthIndicator(WebhookSubscriptionCheck check,
            StripeGatewayProperties properties,
            @Value("${stripe.webhook.subscription-check.enforcement:}") String enforcement) {
        WebhookSubscriptionHealth.Enforcement chosen = enforcement == null || enforcement.isBlank()
                ? WebhookSubscriptionHealth.Enforcement.forEnvironment(properties.resolvedEnvironment())
                : WebhookSubscriptionHealth.Enforcement.valueOf(enforcement.trim().toUpperCase(Locale.ROOT));
        return new WebhookSubscriptionHealth(check, chosen);
    }
}
