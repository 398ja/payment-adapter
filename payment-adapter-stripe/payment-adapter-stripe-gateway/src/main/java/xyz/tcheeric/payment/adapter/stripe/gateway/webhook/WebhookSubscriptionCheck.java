package xyz.tcheeric.payment.adapter.stripe.gateway.webhook;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Checks that every Stripe webhook endpoint subscribes to every event type its handler acts on
 * (payment-adapter#286 item 2).
 *
 * <p>Stripe does not warn about a missing subscription, and the handler cannot see an event it was
 * never sent: on staging the payments endpoint lacked {@code charge.refunded} and
 * {@code charge.dispute.created}, so every refund and dispute was silently lost. Checked once the
 * application is ready and again on the reconcile schedule.
 *
 * <p>Two gauges per endpoint, both bound at zero so an alert sees a healthy zero, not no series:
 * <ul>
 *   <li>{@value #MISSING}: handled events the endpoint does not deliver (all of them when it is
 *       disabled). Held at its last value while Stripe cannot be read.</li>
 *   <li>{@value #CHECK_FAILED}: 1 when the last check did not pass: it could not read the endpoint
 *       (Stripe error, or no endpoint id configured), or it read it and found handled events missing
 *       (imani-deploy#688: in the rc2 preprod window this stayed 0 for an endpoint missing 6 events,
 *       so anything watching only this gauge saw a pass). Else 0. {@value #MISSING} says how many.</li>
 * </ul>
 *
 * <p>{@link #incompleteEndpoints()} names every endpoint known to lose events: one with no endpoint id
 * configured, or one Stripe says does not deliver a handled event. {@link WebhookSubscriptionHealth}
 * fails readiness on it in prod (payment-adapter#362). A Stripe read error is not on that list: it
 * proves nothing about the subscription, so it stays an alert.
 *
 * <p>Never throws and never blocks startup on Stripe: a broken check is an alert, not an outage. Logs
 * endpoint ids and event names only, never a key or signing secret.
 */
@Slf4j
public class WebhookSubscriptionCheck {

    /** Handled events the endpoint is not subscribed to. */
    public static final String MISSING = "imani_stripe_webhook_events_missing";
    /** 1 when the endpoint's subscription could not be checked. */
    public static final String CHECK_FAILED = "imani_stripe_webhook_subscription_check_failed";

    private final List<StripeWebhookEndpoint> endpoints;
    private final StripeWebhookEndpointReader stripe;
    private final Map<String, AtomicLong> missing = new LinkedHashMap<>();
    private final Map<String, AtomicLong> failed = new LinkedHashMap<>();
    private final Map<String, String> incomplete = new ConcurrentHashMap<>();

    public WebhookSubscriptionCheck(List<StripeWebhookEndpoint> endpoints, StripeWebhookEndpointReader stripe,
            MeterRegistry registry) {
        this.endpoints = List.copyOf(endpoints);
        this.stripe = stripe;
        for (StripeWebhookEndpoint endpoint : this.endpoints) {
            missing.put(endpoint.name(), gauge(registry, MISSING, endpoint,
                    "Event types the handler acts on that this Stripe webhook endpoint does not deliver"));
            failed.put(endpoint.name(), gauge(registry, CHECK_FAILED, endpoint,
                    "1 when this Stripe webhook endpoint's subscription could not be checked"));
        }
    }

    private static AtomicLong gauge(MeterRegistry registry, String name, StripeWebhookEndpoint endpoint,
            String description) {
        AtomicLong value = new AtomicLong();
        if (registry != null) {
            Gauge.builder(name, value, AtomicLong::get)
                    .description(description)
                    .tag("endpoint", endpoint.name())
                    .register(registry);
        }
        return value;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        checkAll();
    }

    @Scheduled(fixedDelayString = "${purchase.reconcile.interval:PT10M}",
            initialDelayString = "${purchase.reconcile.interval:PT10M}")
    public void onSchedule() {
        checkAll();
    }

    /** Checks every endpoint. Visible for tests. */
    public void checkAll() {
        for (StripeWebhookEndpoint endpoint : endpoints) {
            try {
                check(endpoint);
            } catch (RuntimeException e) {
                checkFailed(endpoint, "check failed unexpectedly: " + e.getClass().getSimpleName());
            }
        }
    }

    private void check(StripeWebhookEndpoint endpoint) {
        if (!endpoint.isConfigured()) {
            incomplete.put(endpoint.name(), "no endpoint id configured");
            checkFailed(endpoint, "no endpoint id configured, so its enabled_events cannot be checked");
            return;
        }
        StripeWebhookEndpointReader.Subscription subscription;
        try {
            subscription = stripe.read(endpoint.endpointId());
        } catch (StripeWebhookEndpointException e) {
            checkFailed(endpoint, e.getMessage());
            return;
        }
        SortedSet<String> notDelivered = subscription.missing(endpoint.handledEvents());
        missing.get(endpoint.name()).set(notDelivered.size());
        failed.get(endpoint.name()).set(notDelivered.isEmpty() ? 0 : 1);
        if (notDelivered.isEmpty()) {
            incomplete.remove(endpoint.name());
            log.info("Stripe webhook endpoint {} ({}) delivers all {} handled event types",
                    endpoint.name(), endpoint.endpointId(), endpoint.handledEvents().size());
        } else {
            incomplete.put(endpoint.name(), "status " + subscription.status() + ", missing " + notDelivered);
            log.warn("[alert] Stripe webhook endpoint {} ({}, status {}) does not deliver {}: those events are"
                            + " lost. Add them to its enabled_events",
                    endpoint.name(), endpoint.endpointId(), subscription.status(), notDelivered);
        }
    }

    /**
     * Endpoints known to lose events, by name, with why: no endpoint id, or events Stripe does not
     * deliver. Empty when every endpoint was verified complete or could not be read.
     */
    public Map<String, String> incompleteEndpoints() {
        return Map.copyOf(incomplete);
    }

    private void checkFailed(StripeWebhookEndpoint endpoint, String why) {
        failed.get(endpoint.name()).set(1);
        log.warn("[alert] Stripe webhook endpoint {} subscription not checked: {}", endpoint.name(), why);
    }
}
