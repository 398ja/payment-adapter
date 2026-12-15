package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;

/**
 * What the stall and the voucher's holder are told when a card payment is refunded or disputed
 * (imani-wallet#816, umbrella payment-adapter#361 finding 2).
 *
 * <h2>Idempotent by transition, not by event id</h2>
 *
 * <p>A notice is decided by comparing the row before and after a reversal is applied
 * ({@link #between}). Nothing changed means nothing is sent. That one rule covers every way a
 * fact arrives twice: a Stripe redelivery (same event id), the cumulative {@code amount_refunded}
 * re-reported, and the #368 re-check, which re-applies facts under its own synthetic event ids.
 * Keying on the event id alone would notify again for every re-check pass.
 *
 * <p>The {@code notice_id} the wallet dedupes on is a hash of the Stripe event id, the kind and
 * the audience, so a send retried after a lost answer files one bell row, and the event id
 * itself never reaches a wallet.
 *
 * <h2>What the message carries</h2>
 *
 * <p>Fiat minor units and the currency, the voucher id when one exists, and nothing else: no
 * Stripe id of any kind, no sats, no buyer data. The wallet does not trust it either: it re-reads
 * the purchase state before it files or shows anything, so a forged notice can at worst prompt a
 * refresh.
 */
public record CardPaymentNotice(Kind kind, Audience audience, String noticeId, String voucherId,
                                String currency, long paidMinor, long refundedMinor, long backedMinor) {

    /** The rumor's {@code type}, versioned so a wallet can tell a shape it does not read. */
    public static final String TYPE = "imani-card-payment-notice/1";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public enum Kind {
        REFUNDED, PARTLY_REFUNDED, DISPUTE_OPENED, DISPUTE_WON, DISPUTE_LOST;

        String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum Audience {
        STALL, HOLDER;

        String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** The facts a notice is decided from, copied before a reversal is applied. */
    public record Snapshot(long refundedMinor, StripePurchase.DisputeStatus disputeStatus) {
        public static Snapshot of(StripePurchase row) {
            return new Snapshot(row.getRefundedAmountMinor() == null ? 0L : row.getRefundedAmountMinor(),
                    row.getDisputeStatus());
        }
    }

    /**
     * The notice a change warrants, or empty when nothing a person needs to hear about changed.
     *
     * <p>A refund that grows is one notice (full once it reaches the paid amount). A dispute
     * moving to OPEN, WON or LOST is one notice. A dispute re-reported in the state it is already
     * in, or a refund re-reported at the same total, is none.
     */
    public static Optional<Kind> between(Snapshot before, Snapshot after, long paidMinor) {
        if (after.disputeStatus() != before.disputeStatus() && after.disputeStatus() != null) {
            return Optional.of(switch (after.disputeStatus()) {
                case OPEN -> Kind.DISPUTE_OPENED;
                case WON -> Kind.DISPUTE_WON;
                case LOST -> Kind.DISPUTE_LOST;
            });
        }
        if (after.refundedMinor() > before.refundedMinor()) {
            return Optional.of(paidMinor > 0 && after.refundedMinor() >= paidMinor
                    ? Kind.REFUNDED : Kind.PARTLY_REFUNDED);
        }
        return Optional.empty();
    }

    /** The notice for one audience, with amounts as the purchase-state routes report them. */
    public static CardPaymentNotice of(Kind kind, Audience audience, String eventId, StripePurchase row) {
        PurchaseStateController.PurchaseState state = PurchaseStateController.PurchaseState.of(row);
        return new CardPaymentNotice(kind, audience, noticeId(row, kind, audience), row.getVoucherId(),
                state.currency(), state.paid_minor() == null ? 0L : state.paid_minor(),
                state.refunded_amount_minor(), state.backed_minor());
    }

    /** 128 bits of SHA-256 over the event, kind and audience: stable per fact, opaque to the wallet. */
    /**
     * The fact's key, not the Stripe event's: the purchase, the kind, the audience and the fact itself
     * (the refunded total for a refund, the dispute status for a dispute). Two deliveries of the same
     * fact under different event ids (a redelivery, the #368 re-check, a race) share it, so the
     * {@link NoticeLedger} sends one. 128 bits of SHA-256, so no id leaves this service.
     */
    static String noticeId(StripePurchase row, Kind kind, Audience audience) {
        String fact = switch (kind) {
            case REFUNDED, PARTLY_REFUNDED -> "refunded=" + (row.getRefundedAmountMinor() == null ? 0L : row.getRefundedAmountMinor());
            case DISPUTE_OPENED, DISPUTE_WON, DISPUTE_LOST -> "dispute=" + row.getDisputeStatus();
        };
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    ("imani-card-notice|" + row.getEventId() + "|" + kind.wire() + "|" + audience.wire() + "|" + fact)
                            .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public String toJson() {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("type", TYPE);
        n.put("notice_id", noticeId);
        n.put("event", kind.wire());
        n.put("audience", audience.wire());
        if (voucherId != null) {
            n.put("voucher_id", voucherId);
        }
        if (currency != null) {
            n.put("currency", currency);
        }
        n.put("paid_minor", paidMinor);
        n.put("refunded_minor", refundedMinor);
        n.put("backed_minor", backedMinor);
        try {
            return MAPPER.writeValueAsString(n);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
