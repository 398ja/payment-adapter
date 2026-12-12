package xyz.tcheeric.payment.adapter.stripe.webhook.reconcile;

import com.stripe.exception.RateLimitException;
import com.stripe.exception.StripeException;
import com.stripe.model.Charge;
import com.stripe.model.Dispute;
import com.stripe.model.DisputeCollection;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceCollection;
import com.stripe.model.PaymentIntent;
import com.stripe.model.checkout.Session;
import com.stripe.model.checkout.SessionCollection;
import com.stripe.net.RequestOptions;
import com.stripe.param.DisputeListParams;
import com.stripe.param.InvoiceListParams;
import com.stripe.param.PaymentIntentRetrieveParams;
import com.stripe.param.checkout.SessionListParams;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;

/**
 * {@link StripeReconcileSource} over stripe-java. Every call goes through
 * {@link StripeGatewayProperties#requestOptions()} (the api-base guard) and names the connected
 * account. Bounded timeouts: nobody waits on this, but a hung read must not hold the run's lease.
 */
@lombok.extern.slf4j.Slf4j
@RequiredArgsConstructor
public class StripeSdkReconcileSource implements StripeReconcileSource, InstalmentSource, ReversalStateReader {

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_NETWORK_RETRIES = 2;

    private final StripeGatewayProperties properties;

    @Override
    public SessionPage completeSessions(String accountId, Instant from, Instant until, String startingAfter,
            int limit) {
        SessionListParams.Builder params = SessionListParams.builder()
                .setStatus(SessionListParams.Status.COMPLETE)
                .setLimit((long) limit)
                .setCreated(SessionListParams.Created.builder()
                        .setGte(from.getEpochSecond())
                        .setLte(until.getEpochSecond())
                        .build());
        if (startingAfter != null) {
            params.setStartingAfter(startingAfter);
        }
        try {
            SessionCollection page = Session.list(params.build(), options(accountId));
            List<CompletedSession> sessions = page.getData().stream().map(StripeSdkReconcileSource::toSession).toList();
            return new SessionPage(sessions, Boolean.TRUE.equals(page.getHasMore()));
        } catch (StripeException e) {
            throw failure("list Checkout Sessions of " + accountId, e);
        }
    }

    @Override
    public PaymentState paymentState(String accountId, String paymentIntentId) {
        try {
            PaymentIntent intent = PaymentIntent.retrieve(paymentIntentId,
                    PaymentIntentRetrieveParams.builder().addExpand("latest_charge").build(), options(accountId));
            Charge charge = intent.getLatestChargeObject();
            if (charge == null) {
                return new PaymentState(null, orZero(intent.getAmount()), 0L, false);
            }
            long amount = orZero(charge.getAmount());
            long refunded = Boolean.TRUE.equals(charge.getRefunded())
                    ? Math.max(amount, orZero(charge.getAmountRefunded()))
                    : orZero(charge.getAmountRefunded());
            return new PaymentState(charge.getId(), amount, refunded, Boolean.TRUE.equals(charge.getDisputed()));
        } catch (StripeException e) {
            throw failure("read PaymentIntent " + paymentIntentId + " on " + accountId, e);
        }
    }

    @Override
    public ReversalState reversalState(String accountId, String paymentIntentId) {
        PaymentState payment = paymentState(accountId, paymentIntentId);
        Optional<ReversalStateReader.Dispute> dispute = payment.disputed()
                ? latestDispute(accountId, paymentIntentId) : Optional.empty();
        return new ReversalState(payment.chargeId(), payment.amountMinor(), payment.refundedMinor(), dispute);
    }

    private Optional<ReversalStateReader.Dispute> latestDispute(String accountId, String paymentIntentId) {
        try {
            DisputeCollection page = Dispute.list(DisputeListParams.builder()
                    .setPaymentIntent(paymentIntentId)
                    .setLimit(1L)
                    .build(), options(accountId));
            return page.getData().stream().findFirst()
                    .map(d -> new ReversalStateReader.Dispute(d.getId(), d.getStatus(), orZero(d.getAmount())));
        } catch (StripeException e) {
            throw failure("list disputes of PaymentIntent " + paymentIntentId + " on " + accountId, e);
        }
    }

    @Override
    public List<PaidInvoice> paidInvoices(String accountId, String subscriptionId, int limit) {
        try {
            InvoiceCollection page = Invoice.list(InvoiceListParams.builder()
                    .setSubscription(subscriptionId)
                    .setStatus(InvoiceListParams.Status.PAID)
                    .setLimit((long) limit)
                    .build(), options(accountId));
            if (Boolean.TRUE.equals(page.getHasMore())) {
                // A plan has far fewer than 100 instalments (the term is capped at 24); more means an open-ended plan
                // running for years. The newest are read first, which is where a missed one would be.
                log.warn("stripe_reconcile subscription {} has more than {} paid invoices; reading the newest",
                        subscriptionId, limit);
            }
            return page.getData().stream().map(StripeSdkReconcileSource::toPaidInvoice).toList();
        } catch (StripeException e) {
            throw failure("list paid invoices of " + subscriptionId + " on " + accountId, e);
        }
    }

    @Override
    public PlanSession planSession(String accountId, String sessionId) {
        try {
            Session session = Session.retrieve(sessionId, options(accountId));
            return new PlanSession(session.getStatus(), session.getSubscription());
        } catch (StripeException e) {
            throw failure("read plan session " + sessionId + " on " + accountId, e);
        }
    }

    private static PaidInvoice toPaidInvoice(Invoice invoice) {
        Long paidAt = invoice.getStatusTransitions() == null ? null : invoice.getStatusTransitions().getPaidAt();
        long when = paidAt != null ? paidAt : orZero(invoice.getCreated());
        return new PaidInvoice(invoice.getId(), null, orZero(invoice.getAmountPaid()), invoice.getCurrency(),
                Instant.ofEpochSecond(when), Boolean.TRUE.equals(invoice.getLivemode()));
    }

    private RequestOptions options(String accountId) {
        return properties.requestOptions()
                .setApiKey(properties.getSecretKey())
                .setStripeAccount(accountId)
                .setConnectTimeout(CONNECT_TIMEOUT_MS)
                .setReadTimeout(READ_TIMEOUT_MS)
                .setMaxNetworkRetries(MAX_NETWORK_RETRIES)
                .build();
    }

    private static CompletedSession toSession(Session session) {
        Map<String, String> metadata = session.getMetadata() == null ? Map.of() : session.getMetadata();
        return new CompletedSession(session.getId(),
                Instant.ofEpochSecond(orZero(session.getCreated())),
                session.getPaymentStatus(), session.getPaymentIntent(), session.getAmountTotal(),
                session.getCurrency(), metadata, Boolean.TRUE.equals(session.getLivemode()));
    }

    private static long orZero(Long value) {
        return value == null ? 0L : value;
    }

    private static StripeReconcileException failure(String what, StripeException e) {
        return new StripeReconcileException("Could not " + what + ": " + e.getMessage(), e,
                e instanceof RateLimitException);
    }
}
