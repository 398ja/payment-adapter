package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;

/**
 * What the issuer talks to.
 *
 * <p>Two questions and two answers: what is owed, and here is what happened.
 * Everything about coupons stays on the other side of this boundary — the
 * issuer mints and delivers, and reports back only enough for a debt to be
 * verified and closed.
 *
 * <h2>Guarded by {@link PurchaseApiTokenFilter}, and by not being published</h2>
 *
 * <p>These endpoints list every stall's outstanding sales and can mark debts
 * discharged. The token is in the repository; the other half of the protection
 * is a deployment not publishing this port, and neither is sufficient alone.
 *
 * <h2>Cross-stall by nature, which is the cost of central issuance</h2>
 *
 * <p>{@code GET /owed} answers for all stalls at once, because the issuer holds
 * every enrolled stall's credential and works one queue. Per-stall scoping here
 * would be theatre: the caller already holds the keys. That concentration is
 * the honest cost of a central issuer, counted once in {@code imani-wallet}
 * ADR 0009 rather than pretended away here.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/purchases")
@RequiredArgsConstructor
public class PurchaseController {

    /**
     * How many debts one call may return.
     *
     * <p>A bound rather than paging: the queue is drained repeatedly, so a
     * caller that keeps asking sees everything. An unbounded answer on a busy
     * day is a response nobody can hold in memory and a worker that starts by
     * doing nothing for a long time.
     */
    private static final int MAX_BATCH = 100;

    private final StripePurchaseRepository purchases;
    private final PurchaseDischargeService discharges;
    private final OperatorResolution resolutions;

    /** imani-wallet#570: the gift's draft is scrubbed with its purchase. Absent when gifting is off. */
    private xyz.tcheeric.payment.adapter.core.model.repository.PurchaseDraftRepository drafts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDrafts(xyz.tcheeric.payment.adapter.core.model.repository.PurchaseDraftRepository drafts) {
        this.drafts = drafts;
    }

    /**
     * What may be claimed, oldest first: owed rows, and rows whose claim lapsed
     * because the worker holding it died (imani-wallet#96). Listing is not
     * permission to mint; {@link #claim} is.
     */
    @GetMapping("/owed")
    public List<OwedPurchase> owed() {
        return purchases.findClaimable(
                        StripePurchase.Status.OWED, StripePurchase.Status.ISSUING, Instant.now())
                .stream()
                .limit(MAX_BATCH)
                .map(OwedPurchase::of)
                .toList();
    }

    /**
     * Claim one purchase before minting for it (imani-wallet#96).
     *
     * <ul>
     *   <li>200: this caller holds the row until the lease runs out. Mint.</li>
     *   <li>409: somebody else holds it, or it is no longer owed. Do NOT mint.</li>
     *   <li>404: no such purchase.</li>
     * </ul>
     *
     * <p>This is what lets two workers share one queue: the database, not a
     * deployment convention, decides which of them mints.
     */
    @PostMapping("/{eventId}/claim")
    public ResponseEntity<Void> claim(
            @PathVariable String eventId,
            @RequestBody(required = false) ClaimRequest request) {
        PurchaseDischargeService.ClaimResult result =
                discharges.claim(eventId, request == null ? null : request.worker());
        return switch (result) {
            case CLAIMED -> ResponseEntity.ok().build();
            case NOT_CLAIMABLE -> ResponseEntity.status(HttpStatus.CONFLICT).build();
            case UNKNOWN_PURCHASE -> ResponseEntity.notFound().build();
        };
    }

    /**
     * Report that a coupon was issued for one purchase.
     *
     * <p>The verdict is not the caller's to decide. This asks the gateway
     * whether a completed send answered the payment request, so a discharge is
     * evidence rather than a claim, and the status codes say which happened:
     *
     * <ul>
     *   <li>200 — confirmed and closed.</li>
     *   <li>409 — the gateway sees no such send. The debt stands.</li>
     *   <li>503 — the gateway could not be asked. Try again; nothing changed.</li>
     * </ul>
     *
     * <p>503 rather than 500 for the unverifiable case, because it is a
     * retryable condition about a dependency rather than a fault in the
     * request. A caller that retries on 5xx does the right thing by accident,
     * and one that reads the code does it on purpose.
     */
    @PostMapping("/{eventId}/discharge")
    public ResponseEntity<Void> discharge(
            @PathVariable String eventId,
            @RequestBody DischargeRequest request) {

        if (request == null || request.voucherId() == null || request.voucherId().isBlank()) {
            // A discharge with no coupon named is one nobody could trace
            // afterwards, which defeats recording it at all.
            return ResponseEntity.badRequest().build();
        }

        PurchaseDischargeService.Result result =
                discharges.discharge(eventId, request.voucherId(), request.issuerId());

        return switch (result) {
            case DISCHARGED, ALREADY_DISCHARGED -> ResponseEntity.ok().build();
            // REFUNDED is a 409 too: the issuer must stop, and must not retry (#267).
            case REFUSED, REFUNDED -> ResponseEntity.status(HttpStatus.CONFLICT).build();
            case UNVERIFIABLE -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
            case UNKNOWN_PURCHASE -> ResponseEntity.notFound().build();
        };
    }

    /**
     * Report that an attempt failed, without closing anything.
     *
     * <p>Always 202: the report is accepted, and the debt is unchanged by
     * design. Answering 200 would suggest something was resolved.
     */
    @PostMapping("/{eventId}/failure")
    public ResponseEntity<Void> failure(
            @PathVariable String eventId,
            @RequestBody FailureRequest request) {
        discharges.recordFailure(eventId,
                request == null ? null : request.reason(),
                request != null && request.permanent(),
                // A failure that names a coupon is value that already exists,
                // and the debt must leave the mintable queue or the next pass
                // mints another one.
                request == null ? null : request.voucherId(),
                request == null ? null : request.worker(),
                request != null && Boolean.TRUE.equals(request.keepClaim()));
        return ResponseEntity.accepted().build();
    }

    /**
     * The issuer reports that a purchase needs a person (#273). Idempotent: a repeat answers 200
     * and the first reason stands.
     *
     * <ul>
     *   <li>200: parked (now or already). Stop working this purchase.</li>
     *   <li>400: no reason, an unknown one, or a derived one (refunded_after_issue, disputed).</li>
     *   <li>404: no such purchase.</li>
     *   <li>409: closed (discharged, refunded), or another worker holds the live claim.</li>
     *   <li>503: the row changed underneath (optimistic lock); nothing written, retry.</li>
     * </ul>
     */
    @PostMapping("/{eventId}/attention")
    public ResponseEntity<Void> attention(
            @PathVariable String eventId,
            @RequestBody(required = false) AttentionRequest request) {
        StripePurchase.AttentionReason reason =
                request == null ? null : StripePurchase.AttentionReason.fromWire(request.reason());
        if (reason == null) {
            return ResponseEntity.badRequest().build();
        }
        PurchaseDischargeService.AttentionResult result;
        try {
            result = discharges.reportAttention(eventId, reason, request.detail(), request.worker(),
                    request.voucherId());
        } catch (OptimisticLockingFailureException e) {
            // Another writer changed the row meanwhile (@Version, review of #278): nothing was
            // written. Retryable, so 503 like an unverifiable discharge.
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return switch (result) {
            case RECORDED, ALREADY_RECORDED -> ResponseEntity.ok().build();
            case INVALID_REASON -> ResponseEntity.badRequest().build();
            case NOT_ALLOWED -> ResponseEntity.status(HttpStatus.CONFLICT).build();
            case UNKNOWN_PURCHASE -> ResponseEntity.notFound().build();
        };
    }

    /**
     * An operator moves a parked purchase on, or acknowledges a refund or dispute after issue
     * (#273). Same token as every route here: an operator path, not a public one. Idempotent.
     *
     * <p>A {@code retry} of a parked purchase first re-reads its payment live from Stripe (#286): a
     * refund or dispute found there is recorded and the retry refused, and an unreachable Stripe
     * refuses it too.
     *
     * <ul>
     *   <li>200: done (now or already).</li>
     *   <li>400: unknown action, or {@code discharged} with no voucher to name.</li>
     *   <li>404: no such purchase.</li>
     *   <li>409: not parked (or nothing to acknowledge), or {@code retry} of gateway_unrecorded. A
     *       retry refused by the live check carries {@code {error, reason, detail}}.</li>
     *   <li>503: the row changed underneath (optimistic lock), or Stripe could not be read to
     *       confirm a retry; nothing moved, try again.</li>
     * </ul>
     */
    @PostMapping("/{eventId}/resolve")
    public ResponseEntity<?> resolve(
            @PathVariable String eventId,
            @RequestBody(required = false) ResolveRequest request) {
        PurchaseDischargeService.ResolveAction action =
                request == null ? null : PurchaseDischargeService.ResolveAction.fromWire(request.action());
        if (action == null) {
            return ResponseEntity.badRequest().build();
        }
        OperatorResolution.Outcome outcome;
        try {
            outcome = resolutions.resolve(eventId, action, request.voucherId(), request.operator(), request.note());
        } catch (OptimisticLockingFailureException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return switch (outcome) {
            case OperatorResolution.Applied applied -> statusOf(applied.result());
            case OperatorResolution.Refused refused -> ResponseEntity.status(HttpStatus.CONFLICT).body(refused.refusal());
            case OperatorResolution.Unverifiable unverifiable -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "stripe_unavailable", "detail", unverifiable.detail()));
        };
    }

    private static ResponseEntity<?> statusOf(PurchaseDischargeService.ResolveResult result) {
        return switch (result) {
            case RESOLVED, ALREADY_RESOLVED -> ResponseEntity.ok().build();
            case INVALID -> ResponseEntity.badRequest().build();
            case NOT_ALLOWED -> ResponseEntity.status(HttpStatus.CONFLICT).build();
            case UNKNOWN_PURCHASE -> ResponseEntity.notFound().build();
        };
    }

    /** Parked purchases, oldest first, for the operator console (#273). */
    @GetMapping("/attention")
    public List<AttentionPurchase> attentionList() {
        return purchases.findByStatusOrderByCreatedAtAsc(StripePurchase.Status.NEEDS_ATTENTION).stream()
                .limit(MAX_BATCH)
                .map(AttentionPurchase::of)
                .toList();
    }

    /** One parked purchase, with what the operator needs to decide. */
    public record AttentionPurchase(
            String eventId,
            String reason,
            String detail,
            Instant attentionAt,
            String voucherId,
            String stallPubkey,
            Long amountMinor,
            String currency,
            int attempts,
            String lastFailure) {

        static AttentionPurchase of(StripePurchase p) {
            return new AttentionPurchase(p.getEventId(),
                    p.getAttentionReason() == null ? null : p.getAttentionReason().wire(),
                    p.getAttentionDetail(), p.getAttentionAt(), p.getVoucherId(), p.getStallPubkey(),
                    p.getAmountMinor(), p.getCurrency(), p.getAttempts(), p.getLastFailure());
        }
    }

    /**
     * @param reason    {@code gateway_unrecorded}, {@code delivery_exhausted} or {@code stale_issuing}
     * @param detail    free text for the operator, at most 500 characters kept
     * @param worker    who is reporting; a lapsed worker cannot park a row another worker holds
     * @param voucherId the coupon that exists, when one does
     */
    public record AttentionRequest(String reason, String detail, String worker, String voucherId) {
    }

    /**
     * @param action    {@code retry}, {@code discharged} or {@code acknowledge}
     * @param voucherId for {@code discharged}: the coupon delivered by hand, unless the row has one
     * @param operator  who decided, kept on the row
     * @param note      why, kept on the row
     */
    public record ResolveRequest(String action, String voucherId, String operator, String note) {
    }

    /**
     * One debt, in the terms the issuer needs and nothing more.
     *
     * <p>No Stripe session id and no charge object. The one payment handle
     * carried is {@code processorReference}, an opaque string the issuer copies
     * verbatim into a {@code processor} issuance warrant so the STALL can
     * reconcile the coupon against its own Stripe account (imani-wallet#96).
     * The issuer mints coupons; it has no business acting on the payment that
     * funded them, and
     * handing it those ids would invite code that acts on them.
     *
     * @param eventId          the handle for reporting back
     * @param paymentRequestId stamped onto the send, so the discharge can be verified
     * @param connectedAccountId the stall that owes it
     * @param recipientPubkey  who to deliver to, or null for a claim link
     * @param livemode         false for test-mode: an issuer must refuse to mint real value
     */
    public record OwedPurchase(
            String eventId,
            String paymentRequestId,
            /**
             * The stall's NOSTR pubkey, which is what a credential is keyed by.
             * Null when we cannot identify the stall, which the issuer treats
             * as "issue by hand" rather than guessing.
             */
            String stallPubkey,
            String recipientPubkey,
            Long amountMinor,
            String currency,
            boolean livemode,
            int attempts,
            /**
             * The Stripe payment intent, as the REFERENCE a `processor`
             * issuance warrant carries (imani-wallet#96), so the stall can
             * match the coupon to a charge on its own Stripe dashboard. The
             * one payment id exposed, and only as an opaque string to copy
             * into the warrant: the issuer takes no action on it. Null when
             * the webhook did not record one.
             */
            String processorReference,
            /** The gifting draft this debt answers (imani-wallet#410), or null for a wallet purchase. */
            String draftId,
            /** A gift's pinned delivery, or null for a wallet purchase. */
            GiftDelivery delivery,
            /**
             * Custody Phase 3 item 13: the buyer's wallet as holder, or null. Read by purchase-issuer as
             * {@code holder: {quote_pubkey, lock_key}} and forwarded to customer-wallet.
             */
            HolderBlock holder,
            /**
             * imani-wallet#834: the sale nonce the stall signs its issuance record over, or null.
             * purchase-issuer reads it only with its own {@code PURCHASE_SHOP_RECORD=on}.
             */
            String sale) {

        static OwedPurchase of(StripePurchase purchase) {
            return new OwedPurchase(
                    purchase.getEventId(),
                    purchase.getPaymentRequestId(),
                    // NOT connectedAccountId. An acct_… addresses money and a
                    // pubkey addresses issuance, and the issuer needs the
                    // second. It is also deliberately the only stall identifier
                    // exposed: the issuer has no business with the Stripe
                    // account that funded the coupon.
                    purchase.getStallPubkey(),
                    purchase.getRecipientPubkey(),
                    purchase.getAmountMinor(),
                    purchase.getCurrency(),
                    purchase.isLivemode(),
                    purchase.getAttempts(),
                    purchase.getPaymentIntentId(),
                    purchase.getDraftId() == null ? null : purchase.getDraftId().toString(),
                    GiftDelivery.of(purchase),
                    holderOf(purchase),
                    purchase.getImaniSale());
        }

        private static HolderBlock holderOf(StripePurchase purchase) {
            if (purchase.getHolderQuotePubkey() == null || purchase.getHolderLockKey() == null) {
                return null;
            }
            return new HolderBlock(purchase.getHolderQuotePubkey(), purchase.getHolderLockKey());
        }
    }

    /**
     * How a gift is delivered (imani-wallet#410 §4). Only the issuer sees this, behind the bearer
     * token: the sealed link secret travels here once and is scrubbed after the email is accepted.
     */
    public record GiftDelivery(String kind, String refundPubkey, String recipientEmail, String sealed,
            String message, String from, String buyerEmail, int claimWindowDays,
            String gift, String shopKey, String shopUrl, Long codeExpiresAt, String linkPubkey, String mailHalf) {
        static GiftDelivery of(StripePurchase p) {
            if (p.getDeliveryKind() == null) {
                return null;
            }
            return new GiftDelivery(p.getDeliveryKind(), p.getRefundPubkey(), p.getRecipientEmail(), p.getSealedSecret(),
                    p.getGiftMessage(), p.getSenderName(), p.getBuyerEmail(),
                    xyz.tcheeric.payment.adapter.stripe.webhook.gifting.GiftingService.CLAIM_WINDOW_DAYS,
                    p.getGiftKind() == null ? "voucher" : p.getGiftKind(), p.getShopKey(), p.getShopUrl(), p.getCodeExpiresAt(),
                    p.getLinkPubkey(), p.getMailHalf());
        }
    }

    /**
     * Forget a gift's secret and personal data once it is delivered (G4, #410 privacy). Idempotent.
     * {@code all=false} drops only the sealed secret (after the claim email is accepted);
     * {@code all=true} also drops the recipient's email, the message and the buyer's email
     * (after the claim window, or a take-back), and the same fields on the gift's Purchase Draft
     * (imani-wallet#570), so no table keeps either address once the tracker is done.
     */
    @PostMapping("/{eventId}/scrub")
    public ResponseEntity<Void> scrub(@PathVariable String eventId,
            @org.springframework.web.bind.annotation.RequestParam(name = "all", defaultValue = "false") boolean all) {
        var found = purchases.findByEventId(eventId);
        if (found.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        StripePurchase row = found.get();
        row.setSealedSecret(null);
        row.setMailHalf(null);
        if (all) {
            GiftDataRetention.clearPersonalFields(row);
        }
        row.setScrubbedAt(Instant.now());
        row.setUpdatedAt(Instant.now());
        try {
            purchases.save(row);
        } catch (OptimisticLockingFailureException e) {
            // A concurrent writer won; the issuer retries (it keeps its row until this succeeds).
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        if (all && drafts != null && row.getDraftId() != null) {
            drafts.scrubPersonalFields(row.getDraftId());
        }
        return ResponseEntity.noContent().build();
    }

    /**
     * What the recipient did with a delivered gift, reported by the purchase issuer's gift tracker
     * (business metrics, V21). Stored on the purchase so {@link GiftBusinessGauge} counts every gift
     * state from one row, with nothing counted twice.
     *
     * <p>By draft id, the only id the tracker holds. Idempotent: a final outcome (CLAIMED,
     * RETURNED) is never moved back by a late or replayed report (200, unchanged). EXPIRED can
     * still become RETURNED or CLAIMED (a take-back or a late claim). {@code remainingMinor} is a
     * code gift's unspent balance, clamped to 0..amount; CLAIMED means nothing is left.
     *
     * @return 204 recorded, 200 already final, 400 bad body, 404 no such gift, 409 not a gift
     */
    @PostMapping("/gifts/{draftId}/outcome")
    public ResponseEntity<Void> giftOutcome(@PathVariable String draftId, @RequestBody GiftOutcomeRequest request) {
        java.util.UUID id;
        StripePurchase.GiftOutcome outcome;
        try {
            id = java.util.UUID.fromString(draftId);
            outcome = StripePurchase.GiftOutcome.valueOf(request == null || request.outcome() == null
                    ? "" : request.outcome().trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
        if (outcome == StripePurchase.GiftOutcome.PARTLY_USED && request.remainingMinor() == null) {
            return ResponseEntity.badRequest().build();
        }
        var found = purchases.findFirstByDraftId(id);
        if (found.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        StripePurchase row = found.get();
        if (!"handle".equals(row.getDeliveryKind()) && !"email".equals(row.getDeliveryKind())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).build();
        }
        if (row.getGiftOutcome() != null && row.getGiftOutcome().isFinal()) {
            return ResponseEntity.ok().build();
        }
        long amount = row.getAmountMinor() == null ? 0 : row.getAmountMinor();
        Long remaining = request.remainingMinor() == null ? null
                : Math.max(0, Math.min(amount, request.remainingMinor()));
        if (outcome == StripePurchase.GiftOutcome.CLAIMED) {
            remaining = 0L;
        }
        row.setGiftOutcome(outcome);
        if (remaining != null) {
            row.setGiftRemainingMinor(remaining);
        }
        row.setGiftOutcomeAt(Instant.now());
        row.setUpdatedAt(Instant.now());
        try {
            purchases.save(row);
        } catch (OptimisticLockingFailureException e) {
            // A concurrent writer (a discharge, a refund) won; the tracker reports again next sweep.
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.noContent().build();
    }

    /** @param outcome PARTLY_USED | CLAIMED | EXPIRED | RETURNED; @param remainingMinor code gifts only */
    public record GiftOutcomeRequest(String outcome, Long remainingMinor) {
    }

    /**
     * @param worker which worker is claiming, recorded on the row for an
     *               operator. Not an authority: the bearer token is.
     */
    public record ClaimRequest(String worker) {
    }

    /**
     * @param voucherId the coupon minted, required, kept as the trail
     * @param issuerId  who minted it, checked against what the gateway says
     */
    public record DischargeRequest(String voucherId, String issuerId) {
    }

    /**
     * @param reason    what went wrong, for whoever reads the row later
     * @param permanent true when retrying cannot help, e.g. a burnt credential
     * @param voucherId the coupon that WAS minted, when one was. Its presence
     *                  is what tells this service the debt must stop being
     *                  mintable, so omitting it after a successful mint is how
     *                  one payment becomes many coupons.
     * @param worker    who is reporting (imani-wallet#96); a report cannot
     *                  release a claim another worker still holds
     * @param keepClaim the outcome is ambiguous, so the claim is left to lapse
     */
    public record FailureRequest(String reason, boolean permanent, String voucherId,
            String worker, Boolean keepClaim) {
    }
}
