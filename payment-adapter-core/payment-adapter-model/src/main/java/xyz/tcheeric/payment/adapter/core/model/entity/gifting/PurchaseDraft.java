package xyz.tcheeric.payment.adapter.core.model.entity.gifting;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

/**
 * What a gifting-site buyer reviewed, re-checked and pinned before any card form (imani-wallet#410 §3).
 *
 * <p>The delivery target is decided HERE, once, server-side (G-R1). A handle is resolved and its
 * pubkey stored; nothing after review, not a URL parameter, a second tab or the return URL, can
 * change who receives the voucher. One Checkout Session per draft (G-R6).
 *
 * <p>{@link #sealedSecret}, {@link #recipientEmail}, {@link #message} and the emails are excluded
 * from {@code toString} so a stray log line cannot carry them.
 */
@Data
@NoArgsConstructor
@Entity
@Table(name = "purchase_draft")
public class PurchaseDraft {

    public static final String SELF = "self";
    public static final String HANDLE = "handle";
    public static final String EMAIL = "email";
    /** The gift kind of a checkout code for the stall's online shop. */
    public static final String CODE = "code";

    @Id
    private UUID id;

    @Column(name = "stall_pubkey", nullable = false, length = 64)
    private String stallPubkey;

    @Column(name = "stall_handle", length = 320)
    private String stallHandle;

    @Column(name = "amount_minor", nullable = false)
    private Long amountMinor;

    @Column(name = "currency", nullable = false, length = 8)
    private String currency;

    @Column(name = "terms_version", length = 128)
    private String termsVersion;

    @Column(name = "delivery_kind", nullable = false, length = 16)
    private String deliveryKind;

    @Column(name = "recipient_pubkey", length = 64)
    private String recipientPubkey;

    @ToString.Exclude
    @Column(name = "recipient_email", length = 320)
    private String recipientEmail;

    @Column(name = "refund_pubkey", length = 64)
    private String refundPubkey;

    @ToString.Exclude
    @Column(name = "sealed_secret", length = 2048)
    private String sealedSecret;

    /** Custody phase 3 item 14: L, the x-only public key of the email gift's link (v2). Not a secret. */
    @Column(name = "link_pubkey", length = 64)
    private String linkPubkey;

    /** Item 14: the mail half m of a v2 link. Not a key on its own; scrubbed with the seal. Never logged. */
    @ToString.Exclude
    @Column(name = "mail_half", length = 64)
    private String mailHalf;

    @ToString.Exclude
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

    @Column(name = "message", length = 280)
    private String message;

    @ToString.Exclude
    @Column(name = "sender_name", length = 80)
    private String senderName;

    @Column(name = "buyer_pubkey", length = 64)
    private String buyerPubkey;

    @ToString.Exclude
    @Column(name = "buyer_email", length = 320)
    private String buyerEmail;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "invalidated_at")
    private Instant invalidatedAt;

    @Column(name = "checkout_session_id", unique = true)
    private String checkoutSessionId;

    @Column(name = "checkout_url", length = 2048)
    private String checkoutUrl;

    @Column(name = "consumed_at")
    private Instant consumedAt;

    /** Two Pay clicks race on this: the loser re-reads and answers the winner's session. */
    @Version
    @Column(name = "version", nullable = false)
    private long version;

    public boolean isExpired(Instant now) {
        return !expiresAt.isAfter(now);
    }
}
