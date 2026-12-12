package xyz.tcheeric.payment.adapter.stripe.webhook.reconcile;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.DisputeClosure;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener;

/**
 * One-off fix-up for payment-adapter#364. Before it, every non-won close was recorded as LOST, so an
 * inquiry Stripe closed as {@code warning_closed} froze a voucher whose money the merchant kept.
 *
 * <p>Re-reads each LOST Stripe purchase's newest dispute live. Only a row Stripe now reports as
 * restoring ({@link DisputeClosure#RESTORED}) is changed, through the same listener entry point the
 * webhook uses. Dry run first: {@link Mode#DRY_RUN} reads and reports, and changes nothing.
 * Idempotent: a restored row is WON, which the query no longer returns and the transition never
 * overwrites.
 */
@Slf4j
@RequiredArgsConstructor
public class WarningClosedDisputeFixup {

    /** The synthetic event id prefix, so the trail names this fix-up. */
    static final String EVENT_PREFIX = "fixup-364:";

    public enum Mode { DRY_RUN, APPLY }

    /** One LOST row Stripe now reports as restoring. */
    public record Candidate(String purchaseEventId, String paymentIntentId, String stripeStatus) {
    }

    /** What a run found: rows to restore (restored when applied) and rows Stripe could not be read for. */
    public record Report(Mode mode, int examined, List<Candidate> restorable, List<String> unreadable) {
    }

    private final StripePurchaseRepository purchases;
    private final DisputeStatusSource disputes;
    private final StripePurchaseListener listener;

    public Report run(Mode mode) {
        List<StripePurchase> lost = purchases
                .findByDisputeStatusOrderByCreatedAtAsc(StripePurchase.DisputeStatus.LOST)
                .stream().filter(WarningClosedDisputeFixup::isStripe).toList();
        List<Candidate> restorable = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        for (StripePurchase row : lost) {
            readStatus(row, unreadable)
                    .filter(status -> DisputeClosure.ofStripeStatus(status) == DisputeClosure.RESTORED)
                    .ifPresent(status -> restorable.add(
                            new Candidate(row.getEventId(), row.getPaymentIntentId(), status)));
        }
        if (mode == Mode.APPLY) {
            restorable.forEach(this::restore);
        }
        Report report = new Report(mode, lost.size(), List.copyOf(restorable), List.copyOf(unreadable));
        log.warn("dispute_fixup_364 {}: examined {} LOST row(s), {} restorable {}, {} unreadable {}", mode,
                report.examined(), restorable.size(), restorable, unreadable.size(), unreadable);
        return report;
    }

    private Optional<String> readStatus(StripePurchase row, List<String> unreadable) {
        try {
            return disputes.latestDisputeStatus(row.getConnectedAccountId(), row.getPaymentIntentId());
        } catch (StripeReconcileException e) {
            unreadable.add(row.getPaymentIntentId());
            log.warn("dispute_fixup_364 could not read {}: {}", row.getPaymentIntentId(), e.getMessage());
            return Optional.empty();
        }
    }

    private void restore(Candidate candidate) {
        try {
            listener.onPurchaseDisputeClosed(EVENT_PREFIX + candidate.paymentIntentId(),
                    candidate.paymentIntentId(), candidate.stripeStatus());
        } catch (Exception e) {
            throw new IllegalStateException("dispute_fixup_364 could not restore " + candidate.paymentIntentId(), e);
        }
    }

    private static boolean isStripe(StripePurchase row) {
        return StripePurchase.PROCESSOR_STRIPE.equals(row.getProcessor()) && row.getPaymentIntentId() != null;
    }
}
