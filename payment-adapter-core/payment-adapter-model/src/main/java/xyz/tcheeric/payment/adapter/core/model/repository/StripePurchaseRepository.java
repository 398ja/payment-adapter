package xyz.tcheeric.payment.adapter.core.model.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;

/**
 * Reading and writing the debts a card purchase creates.
 *
 * <p>Two readers with different needs. The webhook writes one row and never
 * looks back. The issuer asks "what is owed", works through the answer, and
 * reports each outcome.
 */
public interface StripePurchaseRepository extends CrudRepository<StripePurchase, UUID> {

    /**
     * By Stripe event id, which is how a redelivery is recognised.
     *
     * <p>The unique constraint would catch a duplicate anyway, but as an
     * exception rather than an answer. Asking first turns "Stripe sent it
     * twice" into an ordinary outcome.
     */
    Optional<StripePurchase> findByEventId(String eventId);

    /**
     * imani-wallet#834: the row, locked for the rest of the transaction, so a refund and a claim to
     * ISSUING cannot interleave (the claim's UPDATE waits on this lock and then sees REFUNDED).
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from StripePurchase p where p.eventId = :eventId")
    Optional<StripePurchase> lockByEventId(@Param("eventId") String eventId);

    /**
     * By Checkout Session, which is the PAYMENT rather than the event (card atomicity audit, S1c).
     *
     * <p>One paid session can arrive as two different events: {@code checkout.session.completed}
     * with {@code payment_status=paid} and then {@code checkout.session.async_payment_succeeded},
     * or an event Stripe re-creates. Keyed on the event id alone, each became its own debt and the
     * issuer minted a coupon for each: two vouchers for one payment.
     */
    Optional<StripePurchase> findByCheckoutSessionId(String checkoutSessionId);

    /**
     * By PaymentIntent, which is all a {@code charge.refunded} or {@code charge.dispute.created}
     * carries to find its purchase by (payment-adapter#267). Unique since V14.
     */
    Optional<StripePurchase> findByPaymentIntentId(String paymentIntentId);

    /**
     * By the voucher a purchase was issued as, for the support console (ticket 68). Not unique in
     * the schema, so the newest row answers.
     */
    Optional<StripePurchase> findFirstByVoucherIdOrderByCreatedAtDesc(String voucherId);

    /**
     * One stall's most recent purchases, for its refund-state read (imani-wallet#277). Bounded: the
     * wallet shows recent sales, and an older voucher is looked up by its own reference.
     */
    List<StripePurchase> findTop200ByStallPubkeyOrderByCreatedAtDesc(String stallPubkey);

    /**
     * One stall's most recent purchases that minted a coupon, newest first (imani-wallet#275, the
     * pull on login). Bounded like the refund-state read.
     */
    List<StripePurchase> findTop200ByStallPubkeyAndVoucherIdIsNotNullOrderByCreatedAtDesc(String stallPubkey);

    /**
     * imani-wallet#834: the same list, one page at a time, so a stall's backfill can read EVERY
     * minted card purchase rather than the newest 200 (an older legitimate coupon left out would be
     * refused at the till in enforce). The caller passes a stable sort (created_at, then id).
     */
    org.springframework.data.domain.Slice<StripePurchase> findByStallPubkeyAndVoucherIdIsNotNull(
            String stallPubkey, org.springframework.data.domain.Pageable page);

    /**
     * imani-wallet#570 backstop: gift purchases still holding personal fields long after the gift
     * could matter. A voucher gift is judged by its purchase time ({@code voucherBefore} already
     * allows for the claim window), a code gift by its own expiry ({@code codeBefore}, epoch
     * seconds). Bounded per sweep, oldest first.
     */
    @Query("select p from StripePurchase p where p.deliveryKind is not null"
            + " and (p.buyerEmail is not null or p.recipientEmail is not null or p.giftMessage is not null"
            + " or p.senderName is not null or p.sealedSecret is not null)"
            + " and ((p.giftKind = 'code' and p.codeExpiresAt < :codeBefore)"
            + " or ((p.giftKind is null or p.giftKind <> 'code') and p.createdAt < :voucherBefore))"
            + " order by p.createdAt asc")
    List<StripePurchase> findPersonalDataPastBackstop(
            @Param("voucherBefore") Instant voucherBefore,
            @Param("codeBefore") long codeBefore,
            org.springframework.data.domain.Pageable page);

    /**
     * Every reversal on one stall's issued vouchers in {@code [from, to)} by reversal date, newest first
     * (imani-wallet#817). Unbounded on purpose: the per-stall totals must cover every reversal, not the
     * latest sales. Only reversed rows match (a refund or a dispute), so the set stays small.
     */
    @Query("select p from StripePurchase p where p.stallPubkey = :stall and p.voucherId is not null"
            + " and p.reversedAt is not null and p.reversedAt >= :from and p.reversedAt < :to"
            + " and (p.refundedAmountMinor > 0 or p.disputed = true)"
            + " order by p.reversedAt desc")
    List<StripePurchase> findReversedByStall(
            @Param("stall") String stall, @Param("from") Instant from, @Param("to") Instant to);

    /** By the gift's Purchase Draft, which is the only id the issuer's gift tracker holds (V21). */
    Optional<StripePurchase> findFirstByDraftId(UUID draftId);

    /**
     * Gift purchases (delivery {@code handle} or {@code email}) grouped for
     * {@code imani_product_*{product="gift"}}: one row of
     * {@code [deliveryKind, giftKind, status, giftOutcome, currency, count, sumAmountMinor, sumRemainingMinor]}
     * per group, where remaining is {@code gift_remaining_minor} or, when unknown, the full amount.
     * Read-only, one grouped query per poll, answered from {@code idx_stripe_purchase_delivery_kind}.
     */
    @Query("select p.deliveryKind, p.giftKind, p.status, p.giftOutcome, upper(p.currency), count(p),"
            + " sum(p.amountMinor), sum(coalesce(p.giftRemainingMinor, p.amountMinor))"
            + " from StripePurchase p where p.deliveryKind in :kinds"
            + " group by p.deliveryKind, p.giftKind, p.status, p.giftOutcome, upper(p.currency)")
    List<Object[]> summariseGifts(@Param("kinds") java.util.Collection<String> kinds);

    /**
     * Everything still owed, oldest first.
     *
     * <p>Oldest first because the longest-waiting customer is the one most
     * likely to give up, and because a purchase repeatedly failing must not
     * starve the ones behind it by always being retried last.
     */
    List<StripePurchase> findByStatusOrderByCreatedAtAsc(StripePurchase.Status status);

    /** Purchases whose latest dispute stands as given, oldest first (payment-adapter#364 fix-up). */
    List<StripePurchase> findByDisputeStatusOrderByCreatedAtAsc(StripePurchase.DisputeStatus disputeStatus);

    /**
     * What a worker may claim now, oldest first: every OWED row, and every
     * ISSUING row whose claim has lapsed because its worker died
     * (imani-wallet#96).
     *
     * <p>A lapsed claim must come back into view, or a crash mid-mint would
     * leave a paid purchase stranded forever. It comes back to be CLAIMED
     * again, never minted directly; the re-claim mints under the same
     * idempotency key.
     */
    @Query("select p from StripePurchase p where p.status = :owed"
            + " or (p.status = :issuing and p.claimedUntil < :now)"
            + " order by p.createdAt asc")
    List<StripePurchase> findClaimable(
            @Param("owed") StripePurchase.Status owed,
            @Param("issuing") StripePurchase.Status issuing,
            @Param("now") Instant now);

    /**
     * Claim one purchase for minting: OWED, or ISSUING with a lapsed lease,
     * becomes ISSUING until {@code until} (imani-wallet#96).
     *
     * <p>ONE conditional UPDATE, so the database decides who wins. Two workers
     * racing the same row both issue this statement and exactly one of them
     * gets a row count of 1. That count is the claim: 1 means mint, 0 means
     * somebody else has it or it is no longer owed.
     *
     * @return rows updated, 0 or 1
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update StripePurchase p set p.status = :issuing, p.claimedUntil = :until,"
            + " p.claimedBy = :worker, p.updatedAt = :now, p.version = p.version + 1,"
            // A takeover of a lapsed lease is counted (#273), so a row whose workers keep dying is
            // parked as stale_issuing instead of handed out forever.
            + " p.leaseExpiries = p.leaseExpiries + (case when p.status = :issuing then 1 else 0 end)"
            + " where p.eventId = :eventId"
            + " and (p.status = :owed or (p.status = :issuing and p.claimedUntil < :now))")
    int claim(
            @Param("eventId") String eventId,
            @Param("worker") String worker,
            @Param("now") Instant now,
            @Param("until") Instant until,
            @Param("owed") StripePurchase.Status owed,
            @Param("issuing") StripePurchase.Status issuing);

    /**
     * ISSUED rows whose discharge is worth asking about again, least recently
     * looked at first (payment-adapter#260 review, PA-2).
     *
     * <p>Bounded on both ends: only rows not touched since {@code dueBefore}
     * (back-off), and only rows created after {@code notBefore} (a row nobody
     * could verify for that long needs a person, not another request). The
     * page caps one sweep.
     */
    @Query("select p from StripePurchase p where p.status = :issued"
            + " and p.updatedAt < :dueBefore and p.createdAt > :notBefore"
            + " order by p.updatedAt asc")
    List<StripePurchase> findIssuedDueForRecheck(
            @Param("issued") StripePurchase.Status issued,
            @Param("dueBefore") Instant dueBefore,
            @Param("notBefore") Instant notBefore,
            org.springframework.data.domain.Pageable page);

    /**
     * Purchases in the given (open) statuses, for the paid-unissued gauge (imani-deploy#210).
     *
     * <p>{@code IN} over the open statuses rather than {@code <> DISCHARGED}: discharged rows are
     * kept forever as evidence, so a negative predicate scans a table that only grows, every poll.
     * {@code IN} is answered from {@code idx_stripe_purchase_status (status, created_at)}.
     */
    long countByStatusIn(java.util.Collection<StripePurchase.Status> statuses);

    /**
     * Parked purchases per reason, as {@code [AttentionReason, Long]} pairs, for
     * {@code imani_payments_card_needs_attention} (#273). One grouped query per poll.
     */
    @Query("select p.attentionReason, count(p) from StripePurchase p where p.status = :status"
            + " group by p.attentionReason")
    List<Object[]> countByAttentionReason(@Param("status") StripePurchase.Status status);

    /**
     * Purchases refunded after a coupon exists that no operator has acknowledged since the latest
     * reversal (#273). Informational: refunds of issued coupons are not supported (#265). A REFUNDED
     * row whose in-flight mint landed carries a voucher, so it counts: a coupon with no money.
     */
    @Query("select count(p) from StripePurchase p where p.voucherId is not null"
            + " and p.refundedAmountMinor > 0"
            + " and (p.reversalAcknowledgedAt is null or p.reversalAcknowledgedAt < p.reversedAt)")
    long countUnacknowledgedRefundsAfterIssue();

    /** Disputed purchases no operator has acknowledged since the latest reversal (#273). */
    @Query("select count(p) from StripePurchase p where p.disputed = true"
            + " and (p.reversalAcknowledgedAt is null or p.reversalAcknowledgedAt < p.reversedAt)")
    long countUnacknowledgedDisputes();

    /**
     * Rows nothing automatic will move on, for the Stripe reconciler to park (#272): ISSUING whose
     * claim lapsed before {@code issuingLapsedBefore}, ISSUED created before
     * {@code issuedCreatedBefore}, and every BLOCKED row. Oldest first, one page per run. Scoped to
     * one {@code processor} (V23): each processor's reconciler reads only its own live payments.
     */
    @Query("select p from StripePurchase p where p.processor = :processor and ("
            + "(p.status = :issuing and p.claimedUntil < :issuingLapsedBefore)"
            + " or (p.status = :issued and p.createdAt < :issuedCreatedBefore)"
            + " or p.status = :blocked)"
            + " order by p.createdAt asc")
    List<StripePurchase> findStaleForAttention(
            @Param("processor") String processor,
            @Param("issuing") StripePurchase.Status issuing,
            @Param("issuingLapsedBefore") Instant issuingLapsedBefore,
            @Param("issued") StripePurchase.Status issued,
            @Param("issuedCreatedBefore") Instant issuedCreatedBefore,
            @Param("blocked") StripePurchase.Status blocked,
            org.springframework.data.domain.Pageable page);

    /** When the oldest purchase in the given statuses was paid, or null when there is none. */
    @Query("select min(p.createdAt) from StripePurchase p where p.status in :statuses")
    Instant findOldestCreatedAtByStatusIn(@Param("statuses") java.util.Collection<StripePurchase.Status> statuses);

    /**
     * Parked rows with a PaymentIntent to read, created after {@code createdAfter}, oldest first: one
     * page of the reconciler's rotating live check of NEEDS_ATTENTION rows (#286). The caller keeps the
     * last {@code createdAt} it saw and starts again from the beginning when a page comes back short.
     * Scoped to one {@code processor} (V23), like {@link #findStaleForAttention}.
     */
    @Query("select p from StripePurchase p where p.processor = :processor and p.status = :status"
            + " and p.paymentIntentId is not null"
            + " and p.createdAt > :createdAfter order by p.createdAt asc")
    List<StripePurchase> findWithPaymentIntentCreatedAfter(
            @Param("processor") String processor,
            @Param("status") StripePurchase.Status status,
            @Param("createdAfter") Instant createdAfter,
            org.springframework.data.domain.Pageable page);

    /** How many instalments of a plan have been recorded: the count that decides a fixed-term plan is complete. */
    long countByRecurringPlanId(UUID recurringPlanId);

    /** A plan's instalments that minted a voucher, oldest first: what the buyer's detail screen links to. */
    List<StripePurchase> findByRecurringPlanIdAndVoucherIdIsNotNullOrderByCreatedAtAsc(UUID recurringPlanId);

    /**
     * Delivered purchases still inside the dispute window, oldest first after {@code createdAfter}: one
     * page of the reversal re-check (payment-adapter#362). A voucher here is spendable, so a refund or
     * dispute its webhook never delivered would leave it spendable. A lost dispute and a returned gift
     * are final, so they are not read again. The caller keeps the last {@code createdAt} and {@code id} it saw, so
     * rows paid in the same instant are neither skipped nor read twice.
     */
    @Query("select p from StripePurchase p where p.processor = :processor and p.status in :statuses"
            + " and p.voucherId is not null and p.paymentIntentId is not null"
            + " and (p.createdAt > :createdAfter or (p.createdAt = :createdAfter and p.id > :idAfter))"
            + " and (p.disputeStatus is null or p.disputeStatus <> :lost)"
            + " and (p.giftOutcome is null or p.giftOutcome <> :returned)"
            + " order by p.createdAt asc, p.id asc")
    List<StripePurchase> findDeliveredForReversalRecheck(
            @Param("processor") String processor,
            @Param("statuses") java.util.Collection<StripePurchase.Status> statuses,
            @Param("createdAfter") Instant createdAfter,
            @Param("idAfter") UUID idAfter,
            @Param("lost") StripePurchase.DisputeStatus lost,
            @Param("returned") StripePurchase.GiftOutcome returned,
            org.springframework.data.domain.Pageable page);
}
