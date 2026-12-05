package xyz.tcheeric.payment.adapter.core.model.entity.stripe;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Enumerated;
import jakarta.persistence.EnumType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A coupon purchase that was paid for and has not yet been delivered.
 *
 * <p>This is the durable half of "paid means owed". A webhook records one
 * transactionally with accepting the payment, and something else works it off
 * later. Until that happens the customer has paid and holds nothing, which is
 * recoverable precisely because this row exists.
 *
 * <h2>Why a payments service holds this at all</h2>
 *
 * <p>An Obligation is a coupon concept, and coupons are not this service's
 * business. But the row has to be written in the same breath as accepting the
 * webhook, or the guarantee is not a guarantee, and only this service is in
 * that breath.
 *
 * <p>So the boundary is drawn at meaning rather than at storage. This table
 * records <b>that a purchase was paid and is undischarged</b>, which is a
 * payments fact. It holds no coupon, no token, no face value in coupon terms,
 * and no opinion about what discharging involves. The issuer decides that, and
 * reports back only whether it happened.
 *
 * <p>The name says the same thing: {@code stripe_purchase}, not
 * {@code obligation}. A reader looking for coupon logic will not find it here.
 *
 * <h2>What must never happen to a row</h2>
 *
 * <p><b>It must not be deleted to mean "done".</b> A discharged purchase is
 * evidence that a customer was served, and the row is the only place that
 * evidence lives on this side.
 *
 * <p><b>It must not be marked discharged on an attempt.</b> Only on confirmed
 * issuance. That rule is the whole of {@code imani-woo} ADR 0009 and it is why
 * {@link #voucherId} exists: a discharge names the coupon that discharged it.
 */
@Data
@NoArgsConstructor
@Entity
@Table(name = "stripe_purchase", indexes = {
        @Index(name = "idx_stripe_purchase_event_id", columnList = "event_id", unique = true),
        @Index(name = "uq_stripe_purchase_session", columnList = "checkout_session_id", unique = true),
        @Index(name = "uq_stripe_purchase_payment_intent", columnList = "payment_intent_id", unique = true),
        @Index(name = "idx_stripe_purchase_status", columnList = "status")
})
public class StripePurchase {

    /** What still has to happen to this purchase. */
    public enum Status {
        /** Paid, and nothing minted yet. The only state safe to mint from. */
        OWED,

        /**
         * One worker has claimed this and may be minting right now
         * (imani-wallet#96).
         *
         * <p>Held under a lease ({@link #claimedUntil}). Not in the owed queue,
         * so a second worker cannot mint for it. A worker that dies holding the
         * claim leaves it here until the lease expires, and the re-claim mints
         * under the same idempotency key, so the gateway returns the original
         * coupon rather than a new one.
         */
        ISSUING,

        /**
         * A coupon EXISTS for this purchase and the debt is not closed.
         *
         * <p>The state that stops one payment becoming many coupons. Delivery
         * failed, or the discharge could not be confirmed, and both leave value
         * already created. Left OWED, the next pass would read it as unminted
         * and mint again — one row, unbounded coupons, on a loop that runs
         * every time the worker wakes.
         *
         * <p>Nothing automatic leaves this state. Closing it means confirming
         * the coupon that already exists reached the buyer, which is a
         * discharge; minting another one is never the answer.
         */
        ISSUED,
        /** A coupon was issued and reached the buyer. */
        DISCHARGED,
        /**
         * Something is wrong that retrying will not fix: a burnt credential, a
         * stall that no longer exists. Needs a person, and stays visible until
         * one arrives.
         */
        BLOCKED,
        /**
         * The money went back before any coupon existed (payment-adapter#267,
         * policy on #265). Terminal: never claimed, never minted, never
         * discharged. A coupon that lands anyway (a mint already in flight)
         * is recorded in {@link #voucherId} for a person to see, and the status stays.
         */
        REFUNDED,
        /**
         * Nothing automatic can safely move this on (payment-adapter#273). The reason is in
         * {@link #attentionReason}. Never claimed, never listed as owed; only an operator's
         * {@code /resolve} moves it, back to OWED (nothing minted), ISSUED (a coupon exists), or
         * DISCHARGED (delivered by hand).
         */
        NEEDS_ATTENTION
    }

    /**
     * Why a purchase needs a person (payment-adapter#273). The wire name ({@link #wire()}) is the
     * API value and the {@code reason} label of {@code imani_payments_card_needs_attention}.
     */
    public enum AttentionReason {
        /**
         * gc answered 409 UNRECORDED for the delegated-warrant nonce (gc#232): a first run never
         * completed, so whether a coupon was minted is unknown. Never retried automatically.
         */
        GATEWAY_UNRECORDED(true),
        /** The issuer's delivery outbox gave up (imani-wallet#274, U8). A coupon exists. */
        DELIVERY_EXHAUSTED(true),
        /** The claim lease lapsed too many times: workers keep dying mid-mint. */
        STALE_ISSUING(true),
        /**
         * A coupon exists but its discharge was never confirmed within the re-check horizon
         * (payment-adapter#272 reconciler). No re-mint; a person finds out where it went.
         */
        STALE_ISSUED(true),
        /**
         * The issuer reported a permanent refusal (BLOCKED, e.g. a NIP-98 401) and the live Stripe
         * check found the payment neither refunded nor disputed (#272). Parked so it is seen;
         * {@code retry} once the cause is fixed. Nothing was minted.
         */
        ISSUE_BLOCKED(true),
        /**
         * Disputed before any coupon existed, found by the reconciler's live check (#272). Never
         * minted automatically: a dispute can still be lost (#265).
         */
        DISPUTED_BEFORE_ISSUE(true),
        /**
         * The card issuer flagged the payment as likely fraud before any coupon existed
         * (payment-adapter#351). Never minted automatically: the holder of the coupon would most
         * likely be whoever used the stolen card. A person refunds it, or {@code retry}s it to accept
         * the risk, which also clears the warning.
         */
        FRAUD_WARNING_BEFORE_ISSUE(true),
        /**
         * Paid on a stall's connected account through a Checkout Session that carries no
         * {@code imani_env} tag, so no payment-adapter created it: a Stripe dashboard payment link,
         * the Stripe CLI, or a deployment that does not stamp (staging 2026-11-12, CardPaidNotIssued
         * for 44 h). None of this service's pre-charge checks ran, the stall's readiness for card
         * sales above all, so issuing for it automatically would be a guess. Recorded, never dropped:
         * a person refunds it or {@code retry}s it once the stall can issue. Nothing was minted.
         */
        UNSTAMPED_SESSION(true),
        /** Refunded after a coupon exists. Informational: refunds are not supported (#265). */
        REFUNDED_AFTER_ISSUE(false),
        /** Disputed. Informational: disputes are not supported, nothing is revoked (#265). */
        DISPUTED(false);

        private final boolean parksTheRow;

        AttentionReason(boolean parksTheRow) {
            this.parksTheRow = parksTheRow;
        }

        /**
         * True when the reason is a status (the row is NEEDS_ATTENTION); false when it is derived
         * from Stripe facts on a row whose status does not change.
         */
        public boolean parksTheRow() {
            return parksTheRow;
        }

        public String wire() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /** The reason for a wire name, or null when there is none. */
        public static AttentionReason fromWire(String wire) {
            if (wire == null) {
                return null;
            }
            for (AttentionReason reason : values()) {
                if (reason.wire().equals(wire.trim().toLowerCase(java.util.Locale.ROOT))) {
                    return reason;
                }
            }
            return null;
        }
    }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /**
     * Stripe's event id, and the idempotency key for the whole flow.
     *
     * <p>Unique, because Stripe delivers more than once and a coupon cannot be
     * un-minted. The uniqueness constraint is the last line of defence: it
     * turns a duplicate into a database error rather than a second coupon.
     */
    @Column(name = "event_id", nullable = false, unique = true)
    private String eventId;

    /**
     * The Checkout Session that took the money. One payment, one row (V14): a session paid once is
     * never two debts, whatever events announce it.
     */
    @Column(name = "checkout_session_id", nullable = false, unique = true)
    private String checkoutSessionId;

    /**
     * The id a discharge is verified against.
     *
     * <p>Generated here, when the debt is recorded, and stamped by the issuer
     * onto the send it makes. {@code gateway-core} can then answer whether a
     * COMPLETED send answered it, which turns a discharge from the issuer's
     * word into something checkable — {@code imani-woo} ADR 0009's
     * "fulfilment is confirmed, not asserted".
     *
     * <p>Minted by the party owed an answer, BEFORE the work happens, so it
     * cannot be chosen afterwards to fit whatever occurred. An id the issuer
     * generated at delivery time would verify only that the issuer did
     * something, which is what it already claims.
     */
    @Column(name = "payment_request_id", unique = true)
    private String paymentRequestId;

    @Column(name = "payment_intent_id")
    private String paymentIntentId;

    /** The stall's Stripe account, which was paid. */
    @Column(name = "connected_account_id", nullable = false)
    private String connectedAccountId;

    /**
     * The stall's NOSTR pubkey, which is a different thing entirely.
     *
     * <p>Both identify the same stall and neither substitutes for the other: an
     * {@code acct_…} addresses money, and a pubkey addresses issuance. The
     * issuer looks up a stall's credential by pubkey, so a row carrying only
     * the Stripe id would find no credential and fall back to manual issuance
     * for every card sale — the feature silently doing nothing.
     */
    @Column(name = "stall_pubkey")
    private String stallPubkey;

    /**
     * Who the coupon is for, as a Nostr pubkey, or null when the buyer had no
     * wallet and takes delivery by claim link instead.
     */
    @Column(name = "recipient_pubkey")
    private String recipientPubkey;

    @Column(name = "amount_minor", nullable = false)
    private Long amountMinor;

    @Column(name = "currency", nullable = false)
    private String currency;

    /**
     * Test-mode traffic, kept rather than discarded.
     *
     * <p>An issuer must refuse to mint real value from a test payment, and it
     * can only refuse if it is told. Dropping these rows at the webhook would
     * hide a misconfigured deployment instead of making it visible.
     */
    @Column(name = "livemode", nullable = false)
    private boolean livemode;

    /** Stripe's rows say {@code stripe}; PayPal's (V23, ADR 0002) say {@code paypal}. */
    public static final String PROCESSOR_STRIPE = "stripe";
    public static final String PROCESSOR_PAYPAL = "paypal";

    /**
     * Whose payment this is (V23). The ledger is shared because its meaning is not Stripe's; this is
     * what keeps a Stripe-only reader (the Stripe reconciler, the live check) off a PayPal row. For a
     * PayPal row {@link #checkoutSessionId} is the order id, {@link #paymentIntentId} the capture id
     * and {@link #connectedAccountId} the PayPal merchant id.
     */
    @Column(name = "processor", nullable = false, length = 16)
    private String processor = PROCESSOR_STRIPE;

    public boolean isPaypal() {
        return PROCESSOR_PAYPAL.equals(processor);
    }

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    /**
     * The coupon that discharged this, set only when {@link Status#DISCHARGED}.
     *
     * <p>Present so a discharge is evidence rather than an assertion. A row
     * marked discharged with no voucher id is a bug, and one that can be
     * detected after the fact.
     */
    @Column(name = "voucher_id")
    private String voucherId;

    /** When the first voucher id was recorded: the coupon's minting, proof of delivery (V31, #353). */
    @Column(name = "voucher_issued_at")
    private Instant voucherIssuedAt;

    /**
     * Every discharge path records the minted coupon here, so the first one also stamps
     * {@link #voucherIssuedAt} (#353). JPA reads the field directly, so loading a row never stamps it.
     */
    public void setVoucherId(String voucherId) {
        if (this.voucherId == null && voucherId != null && !voucherId.isBlank() && voucherIssuedAt == null) {
            this.voucherIssuedAt = Instant.now();
        }
        this.voucherId = voucherId;
    }

    /**
     * Why this is not discharged yet, in words an operator can act on.
     *
     * <p>Overwritten on each attempt rather than accumulated: the current
     * reason is what matters, and an unbounded log column is how a row becomes
     * unreadable.
     */
    @Column(name = "last_failure", length = 500)
    private String lastFailure;

    /**
     * How many times issuance has been tried.
     *
     * <p>Not a retry limit. Nothing gives up on a debt; this exists so that a
     * purchase failing forever can be found and looked at, which a timestamp
     * alone makes harder.
     */
    @Column(name = "attempts", nullable = false)
    private int attempts;

    /**
     * Until when the current claim holds, set with {@link Status#ISSUING}.
     *
     * <p>Past it, the claim is abandoned (the worker died) and the row may be
     * claimed again. Null outside ISSUING.
     */
    @Column(name = "claimed_until")
    private Instant claimedUntil;

    /** Which worker holds the claim, for an operator reading the row. */
    @Column(name = "claimed_by", length = 128)
    private String claimedBy;

    /**
     * Cumulative {@code amount_refunded} Stripe reported, in minor units; null when never refunded.
     *
     * <p>Kept on every row, issued or not. Refunds are not supported yet (#265): after issue this is
     * a record only, so backed = paid - refunded stays derivable.
     */
    @Column(name = "refunded_amount_minor")
    private Long refundedAmountMinor;

    /**
     * The dispute currently removes the backing: true while a dispute is open or after it was lost,
     * false again once the stall wins it (imani-wallet#277). The redeem guard reads this.
     */
    @Column(name = "disputed", nullable = false)
    private boolean disputed;

    /** How the latest dispute stands, or null when never disputed (V22, imani-wallet#277). */
    @Enumerated(EnumType.STRING)
    @Column(name = "dispute_status", length = 8)
    private DisputeStatus disputeStatus;

    /** A dispute's state as Stripe reports it, reduced to what changes the backing. */
    public enum DisputeStatus {
        /** {@code charge.dispute.created}: not spendable while open. */
        OPEN,
        /** {@code charge.dispute.closed} with {@code status=won}: the backing is restored. */
        WON,
        /** Closed any other way: the money is gone, as for a refund. */
        LOST
    }

    /** Stripe's dispute id ({@code dp_…}) of the latest dispute (V31, #353). */
    @Column(name = "dispute_id", length = 255)
    private String disputeId;

    /** Stripe's dispute {@code reason}, e.g. {@code fraudulent} (V31, #353). Orders the evidence pack. */
    @Column(name = "dispute_reason", length = 64)
    private String disputeReason;

    /** {@code evidence_details.due_by}: the stall's deadline to answer the dispute (V31, #353). */
    @Column(name = "dispute_evidence_due_by")
    private Instant disputeEvidenceDueBy;

    /**
     * payment-adapter#353 retention option (a): the buyer's email is kept until
     * {@code max(payment + 180 days, dispute closed)}, so a card dispute (filed up to 120 days after
     * payment, sometimes later) can still be answered with it. Every other personal field is scrubbed
     * on the tracker's schedule as before.
     */
    public static final java.time.Duration BUYER_EMAIL_DISPUTE_HOLD = java.time.Duration.ofDays(180);

    /** Whether the buyer's email must be kept for a dispute right now (#353, option a). */
    public boolean isBuyerEmailHeld(Instant now) {
        if (disputeStatus == DisputeStatus.OPEN) {
            return true;
        }
        return createdAt != null && now.isBefore(createdAt.plus(BUYER_EMAIL_DISPUTE_HOLD));
    }

    /** When the latest refund or dispute was recorded. */
    @Column(name = "reversed_at")
    private Instant reversedAt;

    /**
     * When the card issuer first flagged this payment as likely fraud ({@code
     * radar.early_fraud_warning.created}, payment-adapter#351, V29); null when it never did. About
     * 40% of these become fraud disputes, so the voucher verifies as {@code at_risk} until a dispute,
     * a refund, an operator or time settles it.
     */
    @Column(name = "fraud_warning_at")
    private Instant fraudWarningAt;

    /** Stripe's {@code fraud_type}, e.g. {@code made_with_stolen_card}. */
    @Column(name = "fraud_warning_type", length = 64)
    private String fraudWarningType;

    /** When an operator accepted the warned payment's risk; the warning no longer blocks after this. */
    @Column(name = "fraud_warning_cleared_at")
    private Instant fraudWarningClearedAt;

    /** Visa and Mastercard allow a cardholder about 120 days from payment to dispute it. */
    public static final java.time.Duration FRAUD_DISPUTE_WINDOW = java.time.Duration.ofDays(120);

    /**
     * payment-adapter#351. True while an early fraud warning still holds the voucher: warned, not
     * cleared by an operator, and still inside the dispute window from payment, after which no fraud
     * dispute can follow. A dispute or refund outranks this wherever both are read.
     */
    public boolean hasOpenFraudWarning(Instant now) {
        if (fraudWarningAt == null || fraudWarningClearedAt != null) {
            return false;
        }
        Instant paidAt = createdAt != null ? createdAt : fraudWarningAt;
        return now.isBefore(paidAt.plus(FRAUD_DISPUTE_WINDOW));
    }

    /** Why this is NEEDS_ATTENTION; null otherwise, and cleared on resolve (#273). */
    @Enumerated(EnumType.STRING)
    @Column(name = "attention_reason", length = 32)
    private AttentionReason attentionReason;

    /** What the reporter said, for the operator. */
    @Column(name = "attention_detail", length = 500)
    private String attentionDetail;

    /** When the row was parked. */
    @Column(name = "attention_at")
    private Instant attentionAt;

    /**
     * How many times a lapsed claim was taken over (#273). Past the limit the claim parks the row
     * as {@link AttentionReason#STALE_ISSUING} instead of handing it out again.
     */
    @Column(name = "lease_expiries", nullable = false)
    private int leaseExpiries;

    /** Who last resolved an attention row, and what they said: the audit trail of a manual move. */
    @Column(name = "resolved_by", length = 128)
    private String resolvedBy;

    @Column(name = "resolution_note", length = 500)
    private String resolutionNote;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    /**
     * When an operator acknowledged the latest refund or dispute after issue. A later reversal
     * ({@link #reversedAt} past this) raises it again.
     */
    @Column(name = "reversal_acknowledged_at")
    private Instant reversalAcknowledgedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * Optimistic lock (review of #278). Every writer saves the whole row, and a discharge holds
     * its copy for seconds while it asks the gateway. Without this, a refund recorded meanwhile
     * (REFUNDED, already acknowledged to Stripe) is silently overwritten by the stale copy, or a
     * refund handler's stale copy erases a discharge. The late writer now fails and retries.
     */
    @Version
    @Column(name = "version", nullable = false)
    private long version;

    // ─── imani-wallet#410: a gift's pinned delivery, copied from its Purchase Draft ───

    /** The draft this payment answered, or null for a wallet purchase. */
    @Column(name = "draft_id")
    private UUID draftId;

    /** {@code self}, {@code handle} or {@code email}; null for a wallet purchase. */
    @Column(name = "delivery_kind", length = 16)
    private String deliveryKind;

    /** R: the key an unclaimed gift returns to. */
    @Column(name = "refund_pubkey", length = 64)
    private String refundPubkey;

    /** Personal data. Scrubbed after delivery. Never logged. */
    @Column(name = "recipient_email", length = 320)
    private String recipientEmail;

    /** The link secret sealed to the issuer (G4). Scrubbed once the email is accepted. Never logged. */
    @Column(name = "sealed_secret", length = 2048)
    private String sealedSecret;

    /** imani-wallet#410: {@code code} for a checkout-code gift; null for a voucher. */
    @Column(name = "gift_kind", length = 16)
    private String giftKind;

    /** S: the shop's redeem key a code gift is locked to (contract §4), pinned at review. */
    @Column(name = "shop_key", length = 64)
    private String shopKey;

    /** x for a code gift, epoch seconds, pinned at draft (every part's locktime). */
    @Column(name = "code_expires_at")
    private Long codeExpiresAt;

    /** The online shop the code is spent at, for the recipient's email. */
    @Column(name = "shop_url", length = 2048)
    private String shopUrl;

    @Column(name = "gift_message", length = 280)
    private String giftMessage;

    @Column(name = "sender_name", length = 80)
    private String senderName;

    /** A guest's email, for the receipt and return link. Personal data. */
    @Column(name = "buyer_email", length = 320)
    private String buyerEmail;

    @Column(name = "scrubbed_at")
    private Instant scrubbedAt;

    // ─── Business metrics: a delivered gift's outcome, reported by the purchase issuer (V21) ───

    /** What the recipient did with a delivered gift (V21); null while nothing is known. */
    public enum GiftOutcome {
        /** A code gift with part of its value spent and some left. */
        PARTLY_USED,
        /** Claimed (voucher) or spent in full (code). */
        CLAIMED,
        /** The claim window or the code lapsed with value left, not yet taken back. */
        EXPIRED,
        /** Back with the buyer: a take-back after the claim window. */
        RETURNED;

        /** CLAIMED and RETURNED are final: a late or replayed report never moves them back. */
        public boolean isFinal() {
            return this == CLAIMED || this == RETURNED;
        }
    }

    @Enumerated(EnumType.STRING)
    @Column(name = "gift_outcome", length = 16)
    private GiftOutcome giftOutcome;

    /** A code gift's unspent balance, minor units, as last reported; null = the full amount. */
    @Column(name = "gift_remaining_minor")
    private Long giftRemainingMinor;

    @Column(name = "gift_outcome_at")
    private Instant giftOutcomeAt;

    /**
     * The instalment plan this purchase belongs to, or null for a one-off purchase. For an instalment,
     * {@code checkout_session_id} holds the invoice id (see {@code V25__stripe_recurring_plans.sql}).
     */
    @Column(name = "recurring_plan_id")
    private UUID recurringPlanId;
}
