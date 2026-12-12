package xyz.tcheeric.payment.adapter.stripe.gateway.webhook;

import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

/**
 * Turns an incomplete Stripe webhook subscription into a readiness failure (payment-adapter#362).
 *
 * <p>A missing endpoint id or a missing event type means refunds and disputes are never delivered,
 * so the card-backing guard would keep a disputed voucher spendable. In prod that must stop the
 * rollout, not sit in a log line. {@link Enforcement#WARN} (staging, local) reports the same details
 * while staying UP.
 */
@Slf4j
public class WebhookSubscriptionHealth implements HealthIndicator {

    /** What an incomplete subscription does to health. */
    public enum Enforcement {
        /** DOWN: readiness fails until the endpoint delivers every handled event. */
        FAIL,
        /** UP with the problems listed, and the check's own [alert] log lines. */
        WARN;

        /** FAIL for prod, WARN everywhere else, unless configured explicitly. */
        public static Enforcement forEnvironment(String environment) {
            return "prod".equals(environment) || "production".equals(environment) ? FAIL : WARN;
        }
    }

    private final WebhookSubscriptionCheck check;
    private final Enforcement enforcement;

    public WebhookSubscriptionHealth(WebhookSubscriptionCheck check, Enforcement enforcement) {
        this.check = check;
        this.enforcement = enforcement;
        log.info("Stripe webhook subscription health enforcement: {}", enforcement);
    }

    @Override
    public Health health() {
        Map<String, String> incomplete = check.incompleteEndpoints();
        if (incomplete.isEmpty()) {
            return Health.up().withDetail("enforcement", enforcement.name()).build();
        }
        Health.Builder health = enforcement == Enforcement.FAIL ? Health.down() : Health.up();
        return health.withDetail("enforcement", enforcement.name())
                .withDetail("incomplete", incomplete)
                .build();
    }
}
