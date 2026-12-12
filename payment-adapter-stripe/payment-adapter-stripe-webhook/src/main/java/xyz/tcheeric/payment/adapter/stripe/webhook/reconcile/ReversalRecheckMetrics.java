package xyz.tcheeric.payment.adapter.stripe.webhook.reconcile;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.ReversalRecheck.DriftKind;

/**
 * What {@link ReversalRecheck} reports (payment-adapter#362). Every series is registered at zero, so
 * an alert sees a healthy zero instead of no series.
 *
 * <ul>
 *   <li>{@value #DRIFT}{@code {kind}}: refunds and disputes the re-check recorded because no webhook
 *       did. Non-zero means webhooks are lost: check the endpoint, its secret and its event list.</li>
 *   <li>{@value #RECHECKS}{@code {outcome}}: purchases re-read, by outcome.</li>
 *   <li>{@value #LAST_COMPLETED}: epoch seconds of the last full pass, 0 before the first.</li>
 * </ul>
 */
public class ReversalRecheckMetrics {

    public static final String DRIFT = "imani.stripe.reversal.drift";
    public static final String RECHECKS = "imani.stripe.reversal.rechecks";
    public static final String LAST_COMPLETED = "imani.stripe.reversal.recheck.last.completed.seconds";

    private final Map<DriftKind, Counter> drift = new EnumMap<>(DriftKind.class);
    private final Counter checked;
    private final Counter readFailed;
    private final Counter applyFailed;
    private final AtomicLong lastCompleted = new AtomicLong();

    public ReversalRecheckMetrics(MeterRegistry registry) {
        MeterRegistry target = registry == null ? new SimpleMeterRegistry() : registry;
        for (DriftKind kind : DriftKind.values()) {
            drift.put(kind, Counter.builder(DRIFT)
                    .description("Refunds and disputes recorded by the Stripe re-check because no webhook delivered them")
                    .tag("kind", kind.name().toLowerCase(Locale.ROOT))
                    .register(target));
        }
        checked = recheckCounter(target, "checked");
        readFailed = recheckCounter(target, "read_failed");
        applyFailed = recheckCounter(target, "apply_failed");
        Gauge.builder(LAST_COMPLETED, lastCompleted, AtomicLong::get)
                .description("Epoch seconds of the last complete Stripe reversal re-check, 0 before the first")
                .register(target);
    }

    private static Counter recheckCounter(MeterRegistry registry, String outcome) {
        return Counter.builder(RECHECKS)
                .description("Delivered card purchases re-read from Stripe for refunds and disputes, by outcome")
                .tag("outcome", outcome)
                .register(registry);
    }

    void drift(DriftKind kind) {
        drift.get(kind).increment();
    }

    void checked() {
        checked.increment();
    }

    void readFailed() {
        readFailed.increment();
    }

    void applyFailed() {
        applyFailed.increment();
    }

    void completed(Instant at) {
        lastCompleted.set(at.getEpochSecond());
    }
}
