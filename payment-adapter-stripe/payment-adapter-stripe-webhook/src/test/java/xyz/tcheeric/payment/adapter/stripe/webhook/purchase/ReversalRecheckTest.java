package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.ReversalRecheck;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.ReversalRecheckMetrics;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.ReversalStateReader;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.ReversalStateReader.LatestDispute;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.ReversalStateReader.ReversalState;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.StripeReconcileException;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener.ReversedPurchase;
import xyz.tcheeric.payment.adapter.stripe.webhook.gifting.Nip98Verifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The reversal re-check (payment-adapter#362) end to end inside payment-adapter: Stripe (faked) knows
 * of a refund or dispute, the webhook never arrived, and the re-check feeds it through the real
 * {@link RecordingPurchaseListener} so {@code /purchase-state/ref/{pi}} answers what the gateway's
 * card-backing guard refuses.
 */
class ReversalRecheckTest {

    private static final String READ = "read-token";
    private static final String PI = "pi_3Dropped";
    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");

    private final Map<String, StripePurchase> rows = new HashMap<>();
    private final Map<String, ReversalState> stripe = new HashMap<>();
    private final List<String> stripeReads = new ArrayList<>();
    private StripePurchaseRepository purchases;
    private RecordingPurchaseListener listener;
    private SimpleMeterRegistry registry;
    private boolean enabled = true;

    @BeforeEach
    void setUp() {
        purchases = mock(StripePurchaseRepository.class);
        when(purchases.findByPaymentIntentId(anyString()))
                .thenAnswer(i -> Optional.ofNullable(rows.get(i.<String>getArgument(0))));
        when(purchases.save(any())).thenAnswer(i -> i.getArgument(0));
        when(purchases.findDeliveredForReversalRecheck(anyString(), anyCollection(), any(), any(), any(), any(), any()))
                .thenAnswer(i -> deliveredAfter(i.getArgument(2), i.getArgument(3)).stream()
                        .limit(i.<Pageable>getArgument(6).getPageSize()).toList());
        listener = new RecordingPurchaseListener(purchases, mock(ConnectedStripeAccountRepository.class));
        registry = new SimpleMeterRegistry();
        rows.put(PI, delivered(PI, NOW.minus(Duration.ofDays(3))));
    }

    private List<StripePurchase> deliveredAfter(Instant createdAfter, UUID idAfter) {
        return rows.values().stream()
                .filter(r -> r.getCreatedAt().isAfter(createdAfter)
                        || (r.getCreatedAt().equals(createdAfter) && r.getId().compareTo(idAfter) > 0))
                .sorted((a, b) -> a.getCreatedAt().equals(b.getCreatedAt())
                        ? a.getId().compareTo(b.getId()) : a.getCreatedAt().compareTo(b.getCreatedAt()))
                .toList();
    }

    private static StripePurchase delivered(String paymentIntentId, Instant createdAt) {
        StripePurchase row = new StripePurchase();
        row.setId(UUID.randomUUID());
        row.setEventId("evt_paid_" + paymentIntentId);
        row.setPaymentIntentId(paymentIntentId);
        row.setConnectedAccountId("acct_stall");
        row.setAmountMinor(500L);
        row.setCurrency("eur");
        row.setVoucherId(UUID.randomUUID().toString());
        row.setStatus(StripePurchase.Status.DISCHARGED);
        row.setCreatedAt(createdAt);
        return row;
    }

    private ReversalRecheck recheck() {
        ReversalStateReader reader = (account, paymentIntentId) -> {
            stripeReads.add(paymentIntentId);
            ReversalState state = stripe.get(paymentIntentId);
            if (state == null) {
                throw new StripeReconcileException("Stripe unavailable", null, false);
            }
            return state;
        };
        return new ReversalRecheck(purchases, reader, listener, new TransactionTemplate(inline()),
                new ReversalRecheckMetrics(registry),
                new ReversalRecheck.Settings(enabled, Duration.ofDays(120), 2, 100),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static PlatformTransactionManager inline() {
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return manager;
    }

    private static ReversalState disputed(String status) {
        return new ReversalState("ch_1", 500L, 0L, Optional.of(new LatestDispute("dp_1", status, 500L)));
    }

    private static ReversalState intact() {
        return new ReversalState("ch_1", 500L, 0L, Optional.empty());
    }

    private double drift(String kind) {
        return registry.get(ReversalRecheckMetrics.DRIFT).tag("kind", kind).counter().count();
    }

    private PurchaseStateController.PurchaseState stateTheGuardReads() {
        PurchaseStateController controller = new PurchaseStateController(purchases,
                new Nip98Verifier(Clock.fixed(NOW, ZoneOffset.UTC)), List.of("https://pay.example/"),
                new PurchaseStateController.Credentials(READ, "console-token", "issuer-token", "operator-token"));
        ResponseEntity<?> response = controller.byRef(PI, "Bearer " + READ);
        assertEquals(200, response.getStatusCode().value());
        return (PurchaseStateController.PurchaseState) response.getBody();
    }

    // Webhook dropped: Stripe has an open dispute the row never heard of. One re-check cycle
    // records it, so the guard's read says DISPUTED with nothing backed (422 "disputed:0").
    @Test
    void aDroppedDisputeWebhookIsAppliedByTheRecheckAndTheGuardRefuses() {
        stripe.put(PI, disputed("needs_response"));
        assertFalse(stateTheGuardReads().disputed());

        recheck().sweep();

        PurchaseStateController.PurchaseState state = stateTheGuardReads();
        assertTrue(state.disputed());
        assertEquals(0L, state.backed_minor());
        assertEquals("DISPUTED", state.status());
        assertEquals("OPEN", state.dispute_status());
        assertEquals(1.0, drift("dispute"));
    }

    // Duplicate: the webhook delivered the dispute, then the re-check reads the same state.
    // Same transition path, so the row is unchanged and nothing is counted as lost.
    @Test
    void aDisputeTheWebhookAlreadyRecordedIsNotDriftAndChangesNothing() {
        stripe.put(PI, disputed("needs_response"));
        listener.onPurchaseReversed(new ReversedPurchase("evt_dispute", PI, "ch_1", "acct_stall", null, 500L, true));
        Instant recordedAt = rows.get(PI).getReversedAt();

        recheck().sweep();
        recheck().sweep();

        assertTrue(rows.get(PI).isDisputed());
        assertEquals(StripePurchase.DisputeStatus.OPEN, rows.get(PI).getDisputeStatus());
        assertEquals(recordedAt, rows.get(PI).getReversedAt());
        assertEquals(0.0, drift("dispute"));
    }

    // Idempotent: the second cycle finds the row already matching Stripe.
    @Test
    void aRepeatedRecheckOfADroppedDisputeCountsTheDriftOnce() {
        stripe.put(PI, disputed("needs_response"));

        recheck().sweep();
        recheck().sweep();

        assertEquals(1.0, drift("dispute"));
    }

    // A full refund Stripe knows about and the row does not: recorded, and the guard sees 0 backed.
    @Test
    void aDroppedRefundWebhookIsAppliedByTheRecheck() {
        stripe.put(PI, new ReversalState("ch_1", 500L, 500L, Optional.empty()));

        recheck().sweep();

        assertEquals(500L, rows.get(PI).getRefundedAmountMinor());
        assertEquals(0L, stateTheGuardReads().backed_minor());
        assertEquals("REFUNDED", stateTheGuardReads().status());
        assertEquals(1.0, drift("refund"));
    }

    // The dispute's opening arrived by webhook, its closing did not. The re-check passes Stripe's
    // raw status to the same closing transition the webhook uses.
    @Test
    void aWonDisputeWhoseClosingWebhookWasDroppedRestoresTheVoucher() {
        listener.onPurchaseReversed(new ReversedPurchase("evt_dispute", PI, "ch_1", "acct_stall", null, 500L, true));
        stripe.put(PI, disputed("won"));

        recheck().sweep();

        assertFalse(rows.get(PI).isDisputed());
        assertEquals(StripePurchase.DisputeStatus.WON, rows.get(PI).getDisputeStatus());
        assertEquals(500L, stateTheGuardReads().backed_minor());
        assertEquals(1.0, drift("dispute"));
    }

    // Nothing on Stripe: no listener change, no drift.
    @Test
    void anIntactPurchaseIsLeftAlone() {
        stripe.put(PI, intact());

        recheck().sweep();

        assertFalse(rows.get(PI).isDisputed());
        assertEquals(0.0, drift("dispute") + drift("refund"));
    }

    // One unreadable purchase is counted and the rest of the window is still checked.
    @Test
    void aStripeReadFailureSkipsOnlyThatPurchase() {
        String other = "pi_3Other";
        rows.put(other, delivered(other, NOW.minus(Duration.ofDays(1))));
        stripe.put(other, disputed("needs_response"));

        recheck().sweep();

        assertTrue(rows.get(other).isDisputed());
        assertEquals(1.0, registry.get(ReversalRecheckMetrics.RECHECKS).tag("outcome", "read_failed")
                .counter().count());
    }

    // Page size 2 with five rows, two paid in the same instant: each is read exactly once.
    @Test
    void everyPurchaseInTheWindowIsReadAcrossPages() {
        Instant same = NOW.minus(Duration.ofDays(2));
        for (int i = 0; i < 4; i++) {
            String pi = "pi_3Page" + i;
            rows.put(pi, delivered(pi, i < 2 ? same : NOW.minus(Duration.ofHours(i))));
            stripe.put(pi, intact());
        }
        stripe.put(PI, intact());

        recheck().sweep();

        assertEquals(5, stripeReads.size());
        assertEquals(5, stripeReads.stream().distinct().count());
        assertTrue(registry.get(ReversalRecheckMetrics.LAST_COMPLETED).gauge().value() > 0);
    }

    // purchase.reversal-recheck.enabled=false turns the schedule into a no-op.
    @Test
    void aDisabledRecheckReadsNothing() {
        enabled = false;
        stripe.put(PI, disputed("needs_response"));

        recheck().run();

        assertTrue(stripeReads.isEmpty());
        assertFalse(rows.get(PI).isDisputed());
    }
}
