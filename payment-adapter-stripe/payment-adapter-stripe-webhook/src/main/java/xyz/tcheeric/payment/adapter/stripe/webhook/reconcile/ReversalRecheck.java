package xyz.tcheeric.payment.adapter.stripe.webhook.reconcile;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.ReversalStateReader.LatestDispute;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.ReversalStateReader.ReversalState;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener.ReversedPurchase;

/**
 * Re-reads refund and dispute state from Stripe for every delivered card purchase still inside the
 * dispute window (payment-adapter#362).
 *
 * <p>Refunds and disputes otherwise reach payment-adapter only by webhook. A wrong signing secret, a
 * missing event type or one dropped delivery would leave a disputed or refunded voucher spendable,
 * and the chargeback would land on the stall. This sweep closes that gap.
 *
 * <p>It never maps Stripe states itself. What it reads is handed to the same
 * {@link StripePurchaseListener} methods the webhook calls, so both paths make the same transition
 * and the listener's idempotency covers a webhook and a re-check that see the same change. A change
 * that only the re-check made is drift: a webhook was lost, so it is counted and logged as an alert.
 */
@Slf4j
public class ReversalRecheck {

    static final String EVENT_PREFIX = "reconcile:";
    private static final List<StripePurchase.Status> DELIVERED =
            List.of(StripePurchase.Status.ISSUED, StripePurchase.Status.DISCHARGED);
    private static final UUID FIRST_ID = new UUID(0L, 0L);

    private final StripePurchaseRepository purchases;
    private final ReversalStateReader stripe;
    private final StripePurchaseListener listener;
    private final TransactionTemplate transactions;
    private final ReversalRecheckMetrics metrics;
    private final Settings settings;
    private final Clock clock;

    public ReversalRecheck(StripePurchaseRepository purchases, ReversalStateReader stripe,
            StripePurchaseListener listener, TransactionTemplate transactions, ReversalRecheckMetrics metrics,
            Settings settings, Clock clock) {
        this.purchases = purchases;
        this.stripe = stripe;
        this.listener = listener;
        this.transactions = transactions;
        this.metrics = metrics;
        this.settings = settings;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${purchase.reversal-recheck.interval:PT6H}",
            initialDelayString = "${purchase.reversal-recheck.initial-delay:PT5M}")
    public void run() {
        if (!settings.enabled()) {
            return;
        }
        try {
            sweep();
        } catch (RuntimeException e) {
            log.warn("[alert] Reversal re-check stopped early: {}", e.getMessage());
        }
    }

    /** One full pass over the window. Visible for tests. */
    public void sweep() {
        Instant cursor = clock.instant().minus(settings.disputeWindow());
        UUID cursorId = FIRST_ID;
        int reads = 0;
        List<StripePurchase> page = nextPage(cursor, cursorId);
        while (!page.isEmpty()) {
            for (StripePurchase row : page) {
                if (reads >= settings.maxStripeReadsPerRun()) {
                    log.warn("[alert] Reversal re-check read its cap of {} purchases; the rest wait for the next run",
                            settings.maxStripeReadsPerRun());
                    return;
                }
                recheck(row);
                reads++;
                cursor = row.getCreatedAt();
                cursorId = row.getId();
            }
            page = page.size() < settings.pageSize() ? List.of() : nextPage(cursor, cursorId);
        }
        metrics.completed(clock.instant());
    }

    private List<StripePurchase> nextPage(Instant createdAfter, UUID idAfter) {
        return purchases.findDeliveredForReversalRecheck(StripePurchase.PROCESSOR_STRIPE, DELIVERED, createdAfter, idAfter,
                StripePurchase.DisputeStatus.LOST, StripePurchase.GiftOutcome.RETURNED,
                PageRequest.of(0, settings.pageSize()));
    }

    private void recheck(StripePurchase row) {
        String paymentIntentId = row.getPaymentIntentId();
        ReversalState live;
        try {
            live = stripe.reversalState(row.getConnectedAccountId(), paymentIntentId);
        } catch (StripeReconcileException e) {
            metrics.readFailed();
            log.warn("Reversal re-check could not read {}: {}", paymentIntentId, e.getMessage());
            return;
        }
        metrics.checked();
        try {
            transactions.executeWithoutResult(status -> apply(paymentIntentId, live));
        } catch (RuntimeException e) {
            metrics.applyFailed();
            log.warn("Reversal re-check could not record {} (next run retries): {}", paymentIntentId, e.getMessage());
        }
    }

    private void apply(String paymentIntentId, ReversalState live) {
        Snapshot before = snapshot(paymentIntentId);
        try {
            feedListener(paymentIntentId, before, live);
        } catch (Exception e) {
            throw new IllegalStateException("listener refused the re-checked state of " + paymentIntentId, e);
        }
        Snapshot after = snapshot(paymentIntentId);
        before.driftTo(after).forEach(kind -> {
            metrics.drift(kind);
            log.warn("[alert] Reversal re-check found {} on {} that no webhook delivered: {} -> {}",
                    kind, paymentIntentId, before, after);
        });
    }

    private void feedListener(String paymentIntentId, Snapshot known, ReversalState live) throws Exception {
        if (live.refundedMinor() > known.refundedMinor()) {
            listener.onPurchaseReversed(new ReversedPurchase(
                    EVENT_PREFIX + paymentIntentId + ":refund:" + live.refundedMinor(), paymentIntentId,
                    live.chargeId(), null, live.refundedMinor(), live.amountMinor(), false));
        }
        if (live.dispute().isEmpty()) {
            return;
        }
        LatestDispute dispute = live.dispute().get();
        if (known.disputeStatus() == null) {
            listener.onPurchaseReversed(new ReversedPurchase(
                    EVENT_PREFIX + paymentIntentId + ":dispute:" + dispute.id(), paymentIntentId,
                    live.chargeId(), null, null, dispute.amountMinor(), true));
        }
        listener.onPurchaseDisputeClosed(EVENT_PREFIX + paymentIntentId + ":" + dispute.id() + ":" + dispute.status(),
                paymentIntentId, dispute.status());
    }

    private Snapshot snapshot(String paymentIntentId) {
        return purchases.findByPaymentIntentId(paymentIntentId).map(Snapshot::of)
                .orElseThrow(() -> new IllegalStateException("purchase " + paymentIntentId + " vanished"));
    }

    /** The fields the card-backing guard reads. */
    record Snapshot(long refundedMinor, boolean disputed, StripePurchase.DisputeStatus disputeStatus) {

        static Snapshot of(StripePurchase row) {
            return new Snapshot(row.getRefundedAmountMinor() == null ? 0 : row.getRefundedAmountMinor(),
                    row.isDisputed(), row.getDisputeStatus());
        }

        List<DriftKind> driftTo(Snapshot after) {
            List<DriftKind> kinds = new ArrayList<>();
            if (after.refundedMinor > refundedMinor) {
                kinds.add(DriftKind.REFUND);
            }
            if (after.disputeStatus != disputeStatus || after.disputed != disputed) {
                kinds.add(DriftKind.DISPUTE);
            }
            return kinds;
        }
    }

    /** What arrived by re-check instead of webhook. */
    public enum DriftKind { REFUND, DISPUTE }

    /**
     * @param enabled              {@code purchase.reversal-recheck.enabled}
     * @param disputeWindow        how far back a delivered purchase is still re-read (Stripe: 120 days)
     * @param pageSize             rows read from the database per page
     * @param maxStripeReadsPerRun a bound on one run's Stripe calls
     */
    public record Settings(boolean enabled, Duration disputeWindow, int pageSize, int maxStripeReadsPerRun) {

        public Settings {
            pageSize = Math.max(1, pageSize);
            maxStripeReadsPerRun = Math.max(1, maxStripeReadsPerRun);
        }
    }
}
