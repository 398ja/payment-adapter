package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.time.Instant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.annotation.Transactional;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase.AttentionReason;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.StaleRows;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.DisputeClosure;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener;

/**
 * Records a paid purchase as a debt, and does nothing else.
 *
 * <p>This is the whole of what {@code payment-adapter} does with a coupon
 * purchase. It writes one row and returns. Minting, delivering and discharging
 * belong to the issuer, which holds the keys this service must not.
 *
 * <h2>Why recording is enough to keep the promise</h2>
 *
 * <p>The contract the webhook makes is "paid means owed", not "paid means
 * delivered". A durable row satisfies it: from here the customer is owed a
 * coupon by a stall, that fact survives every process restart, and the worst
 * case is a coupon that arrives late rather than one that never existed.
 *
 * <p>Minting inline would break it rather than strengthen it. The mint can be
 * slow or down, a webhook that waits on it is one Stripe times out and
 * redelivers, and each redelivery is another chance to mint twice for one
 * payment.
 *
 * <h2>The buyer's pubkey, and why null is allowed</h2>
 *
 * <p>It rides on the session metadata, validated before the card was charged.
 * A purchase with none is not an error: that is a buyer with no wallet, who
 * takes delivery by claim link. Refusing here would refuse the customer the
 * hosted purchase page exists to serve.
 */
@Slf4j
@RequiredArgsConstructor
public class RecordingPurchaseListener implements StripePurchaseListener {

    /** Where the buyer's pubkey rides on the Checkout Session. */
    private static final String BUYER_PUBKEY = "buyer_pubkey";

    private final StripePurchaseRepository purchases;

    /**
     * Where a Stripe account id becomes the stall's Nostr pubkey.
     *
     * <p>Resolved HERE, while recording, rather than left for the issuer to
     * work out. The issuer holds no Stripe knowledge by design, and giving it
     * an {@code acct_…} to look a credential up by would find nothing: it
     * would fall back to manual issuance for every card sale and the feature
     * would silently do nothing.
     */
    private final ConnectedStripeAccountRepository accounts;

    /**
     * Registers each new payment request's terms with gateway-core
     * (imani-gateway-core#131). Null in tests and wiring that predate it, which
     * simply skips registration.
     */
    private final GatewayFulfilmentClient fulfilment;

    public RecordingPurchaseListener(StripePurchaseRepository purchases, ConnectedStripeAccountRepository accounts) {
        this(purchases, accounts, null);
    }

    /** Where a gift's pinned delivery comes from (imani-wallet#410). Null where gifting is off. */
    private xyz.tcheeric.payment.adapter.core.model.repository.PurchaseDraftRepository drafts;

    public RecordingPurchaseListener withDrafts(xyz.tcheeric.payment.adapter.core.model.repository.PurchaseDraftRepository drafts) {
        this.drafts = drafts;
        return this;
    }

    /** Who is told about refunds and disputes (imani-wallet#816). NONE until wired. */
    private CardPaymentNotifier notifier = CardPaymentNotifier.NONE;

    private CardPaymentNotifier.NoticeLedger noticeLedger = CardPaymentNotifier.NoticeLedger.NONE;

    /** imani-wallet#816 review: the sent-notice ledger, so the same fact is told once. */
    public RecordingPurchaseListener withNoticeLedger(CardPaymentNotifier.NoticeLedger ledger) {
        this.noticeLedger = ledger == null ? CardPaymentNotifier.NoticeLedger.NONE : ledger;
        return this;
    }

    public RecordingPurchaseListener withNotifier(CardPaymentNotifier notifier) {
        this.notifier = notifier == null ? CardPaymentNotifier.NONE : notifier;
        return this;
    }

    /** Where the gifting draft id rides on the Checkout Session: the ONLY gift metadata Stripe sees. */
    static final String DRAFT_ID = "draft_id";

    /** The session metadata key naming the deployment that created it. */
    static final String ENVIRONMENT =
            xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties.ENVIRONMENT_METADATA_KEY;

    /** This deployment's name, lower-case, or null: then every paid session is recorded, as before. */
    private String environment;

    /** imani-wallet#834: purchase.shop-record.enabled. Off: no sale nonce is stored (see {@link #saleToStore}). */
    private boolean shopRecords;

    /**
     * Record only sessions this deployment created (staging 2026-10-28/29, CardPaidNotIssued).
     *
     * <p>A Connect webhook reports EVERY payment on a stall's connected account, whoever created the
     * session. A developer's local gifting site on staging's test key charged a stall 55 times, and
     * staging recorded each as a debt it owed for a stall with no card sales, which no Buy button and
     * no {@code /checkout/purchase} check could stop: neither was asked.
     */
    public RecordingPurchaseListener withShopRecords(boolean enabled) {
        this.shopRecords = enabled;
        return this;
    }

    /**
     * The nonce to store, only with shop records on. Off, the checkout passes the caller's value
     * through, so two paid checkouts reusing one nonce on a stall would hit the V36 unique index, the
     * webhook would fail forever and the buyer would be charged with no row. Nothing reads it off.
     */
    String saleToStore(java.util.Map<String, String> metadata) {
        return shopRecords ? saleOf(metadata) : null;
    }

    public RecordingPurchaseListener withEnvironment(String environment) {
        this.environment = environment == null || environment.isBlank()
                ? null : environment.trim().toLowerCase(java.util.Locale.ROOT);
        return this;
    }

    /**
     * The deployment a paid session names, when it names one that is not this one. Null when the
     * session is ours, names none (created before stamping, or by a deployment that does not stamp),
     * or this deployment has no name. An unnamed session is still recorded: a missing tag must never
     * drop a payment a real buyer made here. It is recorded parked, though, not owed: see
     * {@link #isUnstamped}.
     */
    String foreignEnvironment(PaidPurchase purchase) {
        return foreignEnvironment(environment, purchase.metadata());
    }

    /**
     * The rule, for anything holding a session's metadata (the reconciler asks it before its live
     * read). {@code ours} null or blank: nothing is foreign.
     */
    public static String foreignEnvironment(String ours, java.util.Map<String, String> metadata) {
        if (ours == null || ours.isBlank()) {
            return null;
        }
        String named = metadata == null ? null : metadata.get(ENVIRONMENT);
        if (named == null || named.isBlank()) {
            return null;
        }
        String normalised = named.trim().toLowerCase(java.util.Locale.ROOT);
        return normalised.equals(ours.trim().toLowerCase(java.util.Locale.ROOT)) ? null : normalised;
    }

    /**
     * True when this deployment has a name and the session names none. A deployment with no name
     * stamps nothing either, so for it every session is unstamped and nothing changes.
     */
    private boolean isUnstamped(PaidPurchase purchase) {
        if (environment == null) {
            return false;
        }
        String named = purchase.metadata() == null ? null : purchase.metadata().get(ENVIRONMENT);
        return named == null || named.isBlank();
    }

    /**
     * Copy the draft's PINNED delivery onto the debt (G-R1): who receives it was decided at review,
     * and nothing on the session, the return URL or a later handle change can alter it. A draft id
     * that names no draft (or a different stall or amount) is recorded with no recipient, which
     * the issuer parks for a person rather than guesses at.
     */
    private void applyDraft(StripePurchase row, PaidPurchase purchase) {
        String raw = purchase.metadata().get(DRAFT_ID);
        if (raw == null || drafts == null) {
            return;
        }
        java.util.UUID id;
        try {
            id = java.util.UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            row.setRecipientPubkey(null);
            return;
        }
        var found = drafts.findById(id);
        row.setDraftId(id);
        if (found.isEmpty()) {
            log.warn("Purchase {} names gift draft {} which does not exist; recorded with no recipient", purchase.eventId(), id);
            row.setRecipientPubkey(null);
            return;
        }
        var d = found.get();
        if (!d.getAmountMinor().equals(purchase.amountMinor())
                || (row.getStallPubkey() != null && !row.getStallPubkey().equals(d.getStallPubkey()))) {
            log.warn("Purchase {} does not match gift draft {} (amount or stall); recorded with no recipient", purchase.eventId(), id);
            row.setRecipientPubkey(null);
            return;
        }
        row.setDeliveryKind(d.getDeliveryKind());
        row.setRecipientPubkey(xyz.tcheeric.payment.adapter.core.model.entity.gifting.PurchaseDraft.EMAIL.equals(d.getDeliveryKind())
                ? null : d.getRecipientPubkey());
        row.setRefundPubkey(d.getRefundPubkey());
        // #410 code gifts: what the issuer mints (null = a voucher), and the shop and x pinned at review.
        row.setGiftKind(d.getGiftKind());
        row.setShopKey(d.getShopKey());
        row.setShopUrl(d.getShopUrl());
        row.setCodeExpiresAt(d.getCodeExpiresAt());
        row.setRecipientEmail(d.getRecipientEmail());
        row.setSealedSecret(d.getSealedSecret());
        row.setLinkPubkey(d.getLinkPubkey());
        row.setMailHalf(d.getMailHalf());
        row.setGiftMessage(d.getMessage());
        row.setSenderName(d.getSenderName());
        row.setBuyerEmail(d.getBuyerEmail());
        if (d.getConsumedAt() == null) {
            d.setConsumedAt(Instant.now());
            // The draft no longer needs its secret: the debt holds it until delivery scrubs it.
            d.setSealedSecret(null);
            d.setMailHalf(null);
            drafts.save(d);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Transactional, because "recorded" has to mean committed. A row written
     * and then lost to a rollback would leave the webhook believing the debt
     * was safe.
     */
    @Override
    @Transactional
    public void onPurchasePaid(PaidPurchase purchase) {
        // Another deployment's checkout (a local dev site on a shared test key): acknowledged, never
        // a debt here. Returning normally lets the webhook mark it processed, so Stripe stops
        // redelivering, and lets the reconciler move its cursor past it.
        String foreign = foreignEnvironment(purchase);
        if (foreign != null) {
            log.warn("purchase_foreign_environment event={} session={} account={} names environment '{}', this is '{}':"
                            + " not recorded", purchase.eventId(), purchase.checkoutSessionId(),
                    purchase.connectedAccountId(), foreign, environment);
            return;
        }

        // Stripe redelivers. The unique constraint would catch it as an
        // exception; asking first makes it an ordinary outcome, and logs it as
        // one so a duplicate does not read like a fault.
        if (purchases.findByEventId(purchase.eventId()).isPresent()) {
            log.info("Purchase {} already recorded; ignoring redelivery", purchase.eventId());
            return;
        }

        // The same PAYMENT under a different event id: completed-and-paid then
        // async_payment_succeeded for one session. One payment is one debt, so
        // the second announcement is acknowledged and records nothing (card
        // atomicity audit S1c; V14 makes the session and pi_ unique as well).
        if (purchase.checkoutSessionId() != null) {
            var existing = purchases.findByCheckoutSessionId(purchase.checkoutSessionId());
            if (existing.isPresent()) {
                log.info("Purchase for session {} already recorded as {}; ignoring event {}",
                        purchase.checkoutSessionId(), existing.get().getEventId(), purchase.eventId());
                return;
            }
        }

        StripePurchase row = new StripePurchase();
        row.setProcessor(purchase.processor() == null ? StripePurchase.PROCESSOR_STRIPE : purchase.processor());
        row.setEventId(purchase.eventId());
        row.setCheckoutSessionId(purchase.checkoutSessionId());
        row.setPaymentIntentId(purchase.paymentIntentId());
        row.setConnectedAccountId(purchase.connectedAccountId());
        // Null when the account is unknown to us, which is a real possibility:
        // Connect delivers events for accounts we may have lost track of. The
        // debt is still recorded, and falls back to manual issuance.
        // A PayPal purchase names its stall from this service's own checkout row (ADR 0002): a
        // PayPal merchant id is not a Stripe account, and looking it up there would find nothing.
        row.setStallPubkey(purchase.stallPubkey() != null ? purchase.stallPubkey()
                : purchase.isPaypal() ? null
                : accounts.findByStripeAccountId(purchase.connectedAccountId())
                        .map(account -> account.getMerchantPubkey())
                        .orElse(null));
        row.setRecipientPubkey(normalisePubkey(purchase.metadata().get(BUYER_PUBKEY)));
        // An instalment names its plan. The plan service built this metadata from Imani's own plan row, never from
        // an event, so the id is trusted here; a malformed one simply leaves the row unlinked.
        String planId = purchase.metadata().get("plan_id");
        if (planId != null) {
            try {
                row.setRecurringPlanId(java.util.UUID.fromString(planId.trim()));
            } catch (IllegalArgumentException e) {
                log.warn("Purchase {} carries a malformed plan_id; recorded unlinked", purchase.eventId());
            }
        }
        applyDraft(row, purchase);
        // Custody Phase 3 item 13: the wallet's holder block, only on a plain wallet purchase to the buyer
        // themself. A gift never carries one, and a block that does not lock to the recorded recipient is
        // dropped, as purchase-issuer would drop it.
        HolderBlock holder = row.getDraftId() == null
                ? HolderBlock.fromMetadata(purchase.metadata(), row.getRecipientPubkey()) : null;
        if (holder != null) {
            row.setHolderQuotePubkey(holder.quotePubkey());
            row.setHolderLockKey(holder.lockKey());
        }
        // imani-wallet#834: the sale nonce the checkout put on the session, in the charset the stall's
        // record accepts. Anything else is dropped: the shop-record path then refuses to mint.
        row.setImaniSale(saleToStore(purchase.metadata()));
        row.setAmountMinor(purchase.amountMinor());
        row.setCurrency(purchase.currency());
        row.setLivemode(purchase.livemode());
        row.setStatus(StripePurchase.Status.OWED);
        // Minted HERE, before any work happens, so a later discharge can be
        // checked against it rather than believed. An id the issuer chose at
        // delivery time would verify only that the issuer did something.
        row.setPaymentRequestId(newPaymentRequestId());
        row.setAttempts(0);
        row.setCreatedAt(Instant.now());
        row.setUpdatedAt(Instant.now());

        // No payment-adapter stamped this session, so none of the checks before a charge ran on it,
        // the stall's readiness to issue above all (staging 2026-11-12: a session made outside this
        // service on a newly onboarded stall sat OWED for 44 h, refused every 15 s for no credential).
        // Recorded, because a real payment must never be dropped for a missing tag, but parked for a
        // person rather than listed as owed: refund it, or retry it once the stall can issue.
        if (isUnstamped(purchase)) {
            Instant now = Instant.now();
            row.setStatus(StripePurchase.Status.NEEDS_ATTENTION);
            row.setAttentionReason(StripePurchase.AttentionReason.UNSTAMPED_SESSION);
            row.setAttentionDetail((purchase.isPaypal() ? "PayPal order carries no " : "checkout session carries no ")
                    + ENVIRONMENT + " tag; this deployment is '"
                    + environment + "'. Not created by payment-adapter, so stall readiness was never checked");
            row.setAttentionAt(now);
            log.warn("purchase_unstamped_session event={} session={} account={}: recorded NEEDS_ATTENTION, not owed",
                    purchase.eventId(), purchase.checkoutSessionId(), purchase.connectedAccountId());
        }

        purchases.save(row);

        log.info("Recorded purchase {} {} by account {} ({} {})",
                purchase.eventId(), row.getStatus(), purchase.connectedAccountId(),
                purchase.amountMinor(), purchase.currency());

        // After commit, not inside the transaction (payment-adapter#260
        // review, PA-5). The PUT can take the client timeout, which would hold
        // a DB connection that long, and a rollback after a 201 would leave a
        // binding for a row that never existed. The cost is a window of
        // milliseconds in which the committed row is visible on /owed before
        // it is registered. That is covered: discharge registers late on
        // "unregistered", and the id reaches nobody but the issuer before its
        // delivery DM, which comes after a mint.
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            register(row);
                        }
                    });
        } else {
            register(row);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>The owner's policy (#265): money back before any coupon exists means the row is
     * REFUNDED and is never minted. After issue, only the facts are recorded: what happens to an
     * issued coupon is still the owner's to decide. A dispute is recorded and changes no status.
     *
     * <p>Idempotent: amounts are Stripe's cumulative totals, so a redelivery writes the same
     * values again. A purchase we never recorded is logged, not refused: refusing would only
     * make Stripe retry an event nothing here can ever act on.
     */
    @Override
    @Transactional
    public void onPurchaseReversed(ReversedPurchase reversal) {
        var found = reversal.paymentIntentId() == null
                ? java.util.Optional.<StripePurchase>empty()
                : purchases.findByPaymentIntentId(reversal.paymentIntentId());
        if (found.isEmpty()) {
            log.warn("{} {} for payment intent {} on account {} matches no recorded purchase; acknowledged",
                    reversal.disputed() ? "Dispute" : "Refund", reversal.eventId(),
                    reversal.paymentIntentId(), reversal.connectedAccountId());
            return;
        }
        StripePurchase row = found.get();
        CardPaymentNotice.Snapshot before = CardPaymentNotice.Snapshot.of(row);
        if (reversal.disputed() && (row.getDisputeStatus() == StripePurchase.DisputeStatus.WON
                || row.getDisputeStatus() == StripePurchase.DisputeStatus.LOST)) {
            // A closed dispute is final. A late dispute.created or a #368 re-check that still sees the
            // dispute must not reopen it, move the backing, or tell anyone again (#816 review).
            log.info("Purchase {} dispute already closed as {}; {} changes nothing",
                    row.getEventId(), row.getDisputeStatus(), reversal.eventId());
            return;
        }
        if (reversal.disputed()) {
            row.setDisputed(true);
            row.setDisputeStatus(StripePurchase.DisputeStatus.OPEN);
            // #365: only the disputed amount is held. Null (no amount sent) holds the whole purchase.
            row.setDisputedAmountMinor(reversal.amountMinor());
        } else {
            // Stripe's amount_refunded is cumulative, so the larger figure is the truth whatever
            // order the events arrive in, and a redelivery changes nothing.
            long reported = reversal.refundedAmountMinor() != null
                    ? reversal.refundedAmountMinor() : reversal.amountMinor() == null ? 0L : reversal.amountMinor();
            long known = row.getRefundedAmountMinor() == null ? 0L : row.getRefundedAmountMinor();
            row.setRefundedAmountMinor(Math.max(known, reported));
            if (isUnissued(row)) {
                row.setStatus(StripePurchase.Status.REFUNDED);
                row.setClaimedUntil(null);
            }
        }
        row.setReversedAt(Instant.now());
        row.setUpdatedAt(Instant.now());
        purchases.save(row);
        log.info("Purchase {} {}: status {}, refunded {} of {}, disputed {}",
                row.getEventId(), reversal.disputed() ? "disputed" : "refunded", row.getStatus(),
                row.getRefundedAmountMinor(), row.getAmountMinor(), row.isDisputed());
        CardPaymentNotifier.AfterCommit.run(CardPaymentNotifier.plan(reversal.eventId(), row, before), notifier, noticeLedger);
    }

    /**
     * {@inheritDoc}
     *
     * <p>payment-adapter#364. The status is mapped by {@link DisputeClosure#ofStripeStatus(String)} and
     * applied by {@link #applyDisputeClosure}. A won dispute is final, so a late or replayed close
     * never overwrites it. An unknown status keeps the block (fail closed), logs at WARN and counts
     * {@value #UNKNOWN_DISPUTE_STATUS_METRIC}.
     */
    @Override
    @Transactional
    public void onPurchaseDisputeClosed(String eventId, String paymentIntentId, String stripeStatus) {
        var found = paymentIntentId == null
                ? java.util.Optional.<StripePurchase>empty()
                : purchases.findByPaymentIntentId(paymentIntentId);
        if (found.isEmpty()) {
            log.warn("Dispute closing {} for payment intent {} matches no recorded purchase; acknowledged",
                    eventId, paymentIntentId);
            return;
        }
        StripePurchase row = found.get();
        DisputeClosure closure = DisputeClosure.ofStripeStatus(stripeStatus);
        if (closure == DisputeClosure.UNKNOWN) {
            reportUnknownDisputeStatus(eventId, row, stripeStatus);
        }
        CardPaymentNotice.Snapshot before = CardPaymentNotice.Snapshot.of(row);
        if (!applyDisputeClosure(row, closure)) {
            return;
        }
        row.setReversedAt(Instant.now());
        row.setUpdatedAt(Instant.now());
        purchases.save(row);
        log.info("Purchase {} dispute closed as {}: {}", row.getEventId(), stripeStatus, row.getDisputeStatus());
        CardPaymentNotifier.AfterCommit.run(CardPaymentNotifier.plan(eventId, row, before), notifier, noticeLedger);
    }

    /** Counts dispute statuses {@link DisputeClosure} does not know, tagged with the raw status. */
    public static final String UNKNOWN_DISPUTE_STATUS_METRIC = "stripe_dispute_unknown_status_total";

    private static final int MAX_STATUS_TAG_LENGTH = 32;

    private static void reportUnknownDisputeStatus(String eventId, StripePurchase row, String stripeStatus) {
        String tag = stripeStatus == null || stripeStatus.isBlank() ? "none"
                : stripeStatus.length() > MAX_STATUS_TAG_LENGTH
                        ? stripeStatus.substring(0, MAX_STATUS_TAG_LENGTH) : stripeStatus;
        log.warn("[alert] Dispute closing {} on purchase {} has unknown status '{}': the block is kept",
                eventId, row.getEventId(), tag);
        io.micrometer.core.instrument.Metrics.counter(UNKNOWN_DISPUTE_STATUS_METRIC, "status", tag).increment();
    }

    /**
     * The dispute transition (payment-adapter#364), shared by the webhook and every reconciliation
     * path through {@link #onPurchaseDisputeClosed}.
     *
     * @return true when the row changed and must be saved
     */
    static boolean applyDisputeClosure(StripePurchase row, DisputeClosure closure) {
        if (row.getDisputeStatus() == StripePurchase.DisputeStatus.WON) {
            return false;
        }
        StripePurchase.DisputeStatus next = switch (closure) {
            case RESTORED -> StripePurchase.DisputeStatus.WON;
            case LOST -> StripePurchase.DisputeStatus.LOST;
            case STILL_OPEN, UNKNOWN -> row.getDisputeStatus() == null
                    ? StripePurchase.DisputeStatus.OPEN : row.getDisputeStatus();
        };
        boolean blocked = next != StripePurchase.DisputeStatus.WON;
        if (next == row.getDisputeStatus() && blocked == row.isDisputed()) {
            return false;
        }
        row.setDisputeStatus(next);
        row.setDisputed(blocked);
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>payment-adapter#351. The first warning's time and type are kept; a redelivery or a second
     * warning changes nothing. A purchase still waiting to be minted (OWED, or BLOCKED by the issuer)
     * is parked as {@link AttentionReason#FRAUD_WARNING_BEFORE_ISSUE}: issuing it would most likely
     * hand value to whoever used the stolen card. ISSUING is left alone, because a mint may already
     * be in flight and the discharge owns that row; the warning still makes its coupon verify as
     * {@code at_risk}.
     *
     * <p>Never downgrades: a disputed or refunded purchase keeps its status, and the warning is
     * recorded beside it for the operator. Stripe's {@code actionable=false} (already refunded or
     * disputed) is recorded the same way, with nothing parked.
     */
    @Override
    @Transactional
    public void onPurchaseFraudWarning(FraudWarning warning) {
        var found = warning.paymentIntentId() == null
                ? java.util.Optional.<StripePurchase>empty()
                : purchases.findByPaymentIntentId(warning.paymentIntentId());
        if (found.isEmpty()) {
            log.warn("Fraud warning {} for payment intent {} on account {} matches no recorded purchase; acknowledged",
                    warning.eventId(), warning.paymentIntentId(), warning.connectedAccountId());
            return;
        }
        StripePurchase row = found.get();
        if (row.getFraudWarningAt() != null) {
            return;
        }
        Instant now = Instant.now();
        row.setFraudWarningAt(now);
        row.setFraudWarningType(warning.fraudType() == null
                ? null : warning.fraudType().substring(0, Math.min(64, warning.fraudType().length())));
        if (warning.actionable() && awaitsMinting(row) && !row.isDisputed() && !wasRefunded(row)) {
            StaleRows.park(row,
                    AttentionReason.FRAUD_WARNING_BEFORE_ISSUE,
                    "card issuer early fraud warning (" + warning.fraudType() + "), event " + warning.eventId(), now);
        }
        row.setUpdatedAt(now);
        purchases.save(row);
        log.warn("Purchase {} early fraud warning {} ({}): status {}", row.getEventId(), warning.eventId(),
                warning.fraudType(), row.getStatus());
    }

    /** Owed and not yet claimed by a minting worker, or refused by the issuer: nothing is in flight. */
    private static boolean awaitsMinting(StripePurchase row) {
        return row.getVoucherId() == null
                && (row.getStatus() == StripePurchase.Status.OWED || row.getStatus() == StripePurchase.Status.BLOCKED);
    }

    private static boolean wasRefunded(StripePurchase row) {
        return row.getRefundedAmountMinor() != null && row.getRefundedAmountMinor() > 0;
    }

    /**
     * No coupon exists yet. ISSUING counts: a mint may be in flight, and if it lands the
     * discharge records its voucher without closing the row
     * ({@link PurchaseDischargeService}). BLOCKED counts too: nothing was minted.
     */
    private static boolean isUnissued(StripePurchase row) {
        return row.getVoucherId() == null
                && (row.getStatus() == StripePurchase.Status.OWED
                        || row.getStatus() == StripePurchase.Status.ISSUING
                        || row.getStatus() == StripePurchase.Status.BLOCKED);
    }

    /**
     * Bind the new request to this purchase's terms, as soon as its id exists.
     *
     * <p>gateway-core#131 counts a send only when it went to the registered
     * recipient, of the registered issuer and unit, for at least the registered
     * amount. Registering as soon as the row commits, before the issuer has minted or
     * delivered anything, means nobody else can register it first with terms
     * of their own.
     *
     * <p>Best effort, and never fatal: the debt is already recorded. A gateway
     * from before #131 answers 404/405, which the client logs; an outage or a
     * purchase with no buyer key or no known stall is left for
     * {@link PurchaseDischargeService} to register at discharge.
     */
    private void register(StripePurchase row) {
        // imani-wallet#410 G14: a locked gift is registered to pay R, the buyer's refund key.
        String recipient = PurchaseDischargeService.registeredRecipient(row);
        if (fulfilment == null || recipient == null || row.getStallPubkey() == null
                || row.getAmountMinor() == null || row.getCurrency() == null) {
            return;
        }
        try {
            GatewayFulfilmentClient.Registration outcome = fulfilment.register(
                    row.getPaymentRequestId(), recipient, row.getStallPubkey(),
                    row.getAmountMinor(), PurchaseDischargeService.unitOf(row.getCurrency()));
            log.info("Payment request for purchase {}: {}", row.getEventId(), outcome);
        } catch (RuntimeException e) {
            log.warn("Could not register the payment request for purchase {}: {}", row.getEventId(), e.getMessage());
        }
    }

    /**
     * A pubkey worth trying to deliver to, or null.
     *
     * <p>Checked for shape rather than trusted, because metadata is a string
     * map and a malformed key here becomes a coupon sent to nobody. Null and
     * malformed collapse to the same answer deliberately: both mean "no DM
     * recipient", and the claim path serves both.
     */
    /**
     * An id the gateway's fulfilment check can be asked about.
     *
     * <p>128 bits from a secure source. The gateway treats possession of one as
     * evidence of having created it or been shown it, so guessability is the
     * whole security property — it refuses anything shorter than 16 characters
     * for exactly that reason.
     */
    private static String newPaymentRequestId() {
        byte[] bytes = new byte[16];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.HexFormat.of().formatHex(bytes);
    }

    private static String normalisePubkey(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase();
        return trimmed.matches("^[0-9a-f]{64}$") ? trimmed : null;
    }

    private static final java.util.regex.Pattern SALE_NONCE = java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{1,128}$");

    /** imani-wallet#834: {@code imani_sale} from session metadata, or null when absent or malformed. */
    static String saleOf(java.util.Map<String, String> metadata) {
        String sale = metadata == null ? null : metadata.get("imani_sale");
        return sale != null && SALE_NONCE.matcher(sale).matches() ? sale : null;
    }
}
