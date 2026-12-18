package xyz.tcheeric.payment.adapter.stripe.webhook.gifting;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import xyz.tcheeric.payment.adapter.core.model.entity.gifting.PurchaseDraft;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.ConnectedStripeAccount;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.PurchaseDraftRepository;
import xyz.tcheeric.payment.adapter.stripe.gateway.model.StripeCheckoutSession;
import xyz.tcheeric.payment.adapter.stripe.gateway.service.StripeCheckoutService;
import xyz.tcheeric.payment.adapter.stripe.webhook.purchase.StallReadinessClient;

/**
 * The Purchase Draft (imani-wallet#410 §3): create, read, invalidate, and pay.
 *
 * <p>Every check the gifting page made is made again here, because the page is public and the
 * client is not trusted: the stall can be charged, the currency is the stall's, the amount is in
 * bounds, a handle resolves (and its pubkey is PINNED), an email domain takes mail. Then
 * {@link #pay} creates exactly one Checkout Session per draft, whose only metadata is the draft
 * id: no personal data reaches Stripe, and the delivery target cannot change after review.
 *
 * <p>Nothing personal or secret is logged. Log lines name the draft id and the stall only.
 */
@Slf4j
public class GiftingService {

    public static final Duration DRAFT_TTL = Duration.ofMinutes(30);
    /**
     * G17: the most a gift waits to be claimed. The real window is half the stall's voucher validity
     * when that is shorter ({@link #claimWindowDays(int)}), so a gift taken back unclaimed keeps at
     * least half its life: the voucher keeps its original expiry. Mirrors purchase-issuer's
     * {@code claimWindowEnd}, which is what locks it.
     */
    public static final int CLAIM_WINDOW_DAYS = 14;
    public static final int MESSAGE_MAX = 280;
    public static final int FROM_MAX = 80;

    static final String HANDLE_NOT_FOUND = "We couldn't find that handle.";
    static final String HANDLE_IS_STALL = "You can't send a voucher to the stall that sells it.";
    static final String EMAIL_UNDELIVERABLE = "That email address can't receive mail.";
    static final String STALL_BUYER = "Gifts are bought by customers. Sign in with a customer wallet, or buy as a guest.";
    static final String BUYER_UNCHECKED = "We couldn't check your account just now. Try again, or buy as a guest.";
    static final String BUYER_EMAIL_REQUIRED = "We need your email for the receipt and the return link.";
    static final String CHOOSE_RECIPIENT = "Choose who the gift is for.";
    static final String SENDER_EMAIL_REQUIRED = "We need your email to tell you when it's claimed.";
    static final String RETURN_LINK_REQUIRED = "A return link is required to pay for this gift.";
    static final String RETURN_LINK_INVALID = "That return link doesn't belong to this gift.";
    static final String RETURN_LINK_UNSENT = "We couldn't email your return link. Try again.";
    static final String RETURN_LINK_UNAVAILABLE = "Gifts to someone else can't be paid as a guest right now.";
    private static final java.time.format.DateTimeFormatter CLAIM_BY_FORMAT =
            java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.ENGLISH).withZone(java.time.ZoneOffset.UTC);
    static final String MESSAGE_LINKS = "The message can't contain links.";
    static final String RATE_LIMITED = "Too many attempts. Please wait a minute and try again.";
    public static final String DRAFT_EXPIRED = "DRAFT_EXPIRED";
    public static final String DRAFT_INVALIDATED = "DRAFT_INVALIDATED";
    public static final String STALL_TERMS_CHANGED = "STALL_TERMS_CHANGED";
    static final String NOT_A_STALL_TAKING_CARDS = "this stall does not take card payments";
    static final String CHARGES_DISABLED = "this stall cannot accept card payments yet";
    static final String STALL_NOT_READY = "this stall cannot sell vouchers by card right now";
    static final String CARD_SALES_UNAVAILABLE = "card sales temporarily unavailable, try again shortly";

    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern NIP05 = Pattern.compile(
            "^[a-z0-9._-]{1,64}@(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$");
    private static final Pattern EMAIL = Pattern.compile(
            "^[^\\s@<>()\\[\\]\\\\,;:\"]{1,64}@((?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63})$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern URLISH = Pattern.compile(
            "(https?://|www\\.|\\b[a-z0-9-]+\\.(?:com|net|org|io|xyz|casa|co|me|app|link|ly)\\b)", Pattern.CASE_INSENSITIVE);

    private final PurchaseDraftRepository drafts;
    private final ConnectedStripeAccountRepository accounts;
    private final StallReadinessClient readiness;
    private final StripeCheckoutService checkout;
    private final GiftLookups.HandleResolver handles;
    private final GiftLookups.MailDomainChecker mail;
    private final Clock clock;
    private final long maxAmountMinor;
    /** {@code https://gifting.imani.casa/return}, or null for the deployment's purchase URLs. */
    private final String returnUrl;
    private final RateLimiter perRecipient;
    /**
     * Which deliveries may be SOLD. Fails closed: a handle or email gift is accepted only once
     * purchase-issuer can arm it (an issuer-authorised Cashlink lock, imani-wallet#366), because a
     * paid gift that cannot be delivered is a manual refund.
     */
    private java.util.Set<String> enabledKinds = java.util.Set.of();

    /** Guest return-link mailing; both unset refuses guest handle/email pay (fail closed). */
    private ReturnLinkMailer returnLinkMailer;
    private java.util.function.Function<String, Optional<String>> stallNames = pubkey -> Optional.empty();

    /** The stall's voucher validity in days (0 = never), from its signed record; empty = unknown. */
    private java.util.function.Function<String, java.util.OptionalInt> stallValidity = pubkey -> java.util.OptionalInt.empty();

    public GiftingService withStallValidity(java.util.function.Function<String, java.util.OptionalInt> validity) {
        this.stallValidity = validity;
        return this;
    }

    /** Where an email's stall name comes from (the stall's signed profile). */
    public GiftingService withStallNames(java.util.function.Function<String, Optional<String>> names) {
        this.stallNames = names;
        return this;
    }
    private String walletOrigin;

    public GiftingService withReturnLinkMail(ReturnLinkMailer mailer, String walletOrigin) {
        this.returnLinkMailer = mailer;
        this.walletOrigin = walletOrigin == null || walletOrigin.isBlank() ? null : walletOrigin.trim().replaceAll("/+$", "");
        return this;
    }

    static final String KIND_NOT_YET = "Sending a gift this way isn't available yet.";

    public GiftingService withEnabledKinds(java.util.Collection<String> kinds) {
        this.enabledKinds = kinds.stream().map(k -> k.trim().toLowerCase()).filter(k -> !k.isEmpty())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        return this;
    }

    /** Who may buy while signed in: customers only (never a stall). Unset refuses every signed-in buyer. */
    private BuyerRoleReader.Reader buyerRoles = pubkey -> BuyerRoleReader.Standing.UNKNOWN;

    public GiftingService withBuyerRoles(BuyerRoleReader.Reader reader) {
        this.buyerRoles = reader;
        return this;
    }

    public GiftingService(PurchaseDraftRepository drafts, ConnectedStripeAccountRepository accounts,
            StallReadinessClient readiness, StripeCheckoutService checkout, GiftLookups.HandleResolver handles,
            GiftLookups.MailDomainChecker mail, Clock clock, long maxAmountMinor, String returnUrl) {
        this.drafts = drafts;
        this.accounts = accounts;
        this.readiness = readiness;
        this.checkout = checkout;
        this.handles = handles;
        this.mail = mail;
        this.clock = clock;
        this.maxAmountMinor = maxAmountMinor;
        this.returnUrl = returnUrl == null || returnUrl.isBlank() ? null : returnUrl;
        this.perRecipient = new RateLimiter(10, 10.0 / 3600, clock);
    }

    /** An answer for the controller: a status and a body. */
    public record Answer(HttpStatus status, Object body) {
        static Answer error(HttpStatus status, String message) {
            return new Answer(status, Map.of("error", message));
        }
    }

    /**
     * @param sealed     v1: the link secret sealed to the issuer
     * @param linkPubkey v2 (custody phase 3, item 14): L, the link's x-only public key, in place of {@code sealed}
     * @param mailHalf   v2: the mail half m of the split link secret (not a key on its own), or null when
     *                   the buyer sends the link themself
     */
    public record Delivery(String kind, String handle, String email, String refundPubkey, String sealed,
            String linkPubkey, String mailHalf) {

        /** A v1 delivery (sealed link secret). */
        public Delivery(String kind, String handle, String email, String refundPubkey, String sealed) {
            this(kind, handle, email, refundPubkey, sealed, null, null);
        }
    }

    /**
     * {@code GIFTING_RETURN_LINK_FORWARD}: what {@code pay} does with a guest's return link, which
     * carries the refund secret R (item 14). {@code off}: forward it as before; {@code log}: forward it
     * and warn; {@code refuse}: refuse it, so only a {@code refundProof} pays. Default off.
     */
    public enum ReturnLinkForward {
        OFF, LOG, REFUSE;

        public static ReturnLinkForward parse(String value) {
            if (value == null || value.isBlank()) {
                return OFF;
            }
            return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "off" -> OFF;
                case "log" -> LOG;
                case "refuse" -> REFUSE;
                default -> throw new IllegalArgumentException("GIFTING_RETURN_LINK_FORWARD must be off, log or refuse");
            };
        }
    }

    private ReturnLinkForward returnLinkForward = ReturnLinkForward.OFF;

    public GiftingService withReturnLinkForward(ReturnLinkForward mode) {
        this.returnLinkForward = mode == null ? ReturnLinkForward.OFF : mode;
        return this;
    }

    static final String REFUND_PROOF_INVALID = "The proof that you can take this gift back did not check out. Please reload and try again.";
    static final String RETURN_LINK_RETIRED = "Please reload the page: this gift needs the new take-back step.";
    /** 32 bytes, base64url, unpadded: a v2 half. */
    private static final Pattern HALF = Pattern.compile("^[A-Za-z0-9_-]{43}$");
    private static final Pattern SIG_HEX = Pattern.compile("^[0-9a-f]{128}$");

    public record DraftRequest(String stallPubkey, String stallHandle, Long amountMinor, String currency,
            String termsVersion, Delivery delivery, String message, String from, String buyerEmail, String gift) {

        /** Every request before #410 code gifts: a voucher. */
        public DraftRequest(String stallPubkey, String stallHandle, Long amountMinor, String currency,
                String termsVersion, Delivery delivery, String message, String from, String buyerEmail) {
            this(stallPubkey, stallHandle, amountMinor, currency, termsVersion, delivery, message, from, buyerEmail, null);
        }
    }

    static final String SHOP_UNAVAILABLE = "This shop doesn't take codes online right now.";
    static final String SHOP_CHANGED = "SHOP_CHANGED";

    /** The stall's signed online_shop (contract §4). Unset: no stall has one, so no code gift is sold. */
    private java.util.function.Function<String, Optional<BuyerRoleReader.OnlineShop>> onlineShops = pubkey -> Optional.empty();
    private boolean codeGifts;

    /**
     * #410: sell checkout-code gifts. Off unless {@code purchase.gifting.code-gifts} is on, which waits
     * for purchase-issuer to mint and deposit them: a paid code gift nothing can issue is a manual refund.
     */
    public GiftingService withCodeGifts(boolean enabled, java.util.function.Function<String, Optional<BuyerRoleReader.OnlineShop>> shops) {
        this.codeGifts = enabled;
        this.onlineShops = shops;
        return this;
    }

    /**
     * imani-deploy#639: whether imani-checkout-shopify (Imani's Shopify app) holds S. {@code Optional.of(false)}
     * is the only answer that allows a code gift; held, unknown or unreachable refuses it. Unset: every
     * code gift is refused.
     */
    private java.util.function.Function<String, Optional<Boolean>> shopifyKeys = s -> Optional.empty();

    public GiftingService withShopifyKeys(java.util.function.Function<String, Optional<Boolean>> held) {
        this.shopifyKeys = held;
        return this;
    }

    /**
     * imani-deploy#639 (Eric 2026-12-14): a code gift only for a shop whose key S Imani does not hold.
     * The stall-signed platform is self-declared, so it can only narrow, never allow on its own: it
     * must name a self-hosted plugin, the shop must not live on {@code *.myshopify.com}, and Imani's
     * Shopify app must answer that it does not hold S. Any doubt refuses (fail closed).
     */
    boolean codeGiftable(BuyerRoleReader.OnlineShop shop) {
        if (!shop.takesCodeGifts() || BuyerRoleReader.OnlineShop.onShopifyHost(shop.url())) {
            return false;
        }
        Optional<Boolean> held;
        try {
            held = shopifyKeys.apply(shop.redeemKey());
        } catch (RuntimeException e) {
            return false;
        }
        return held != null && held.isPresent() && !held.get();
    }

    // ─── create ─────────────────────────────────────────────────────────────

    /** @param buyerPubkey the NIP-98 signer, or null for a guest */
    public Answer create(DraftRequest req, String buyerPubkey) {
        if (req == null || req.stallPubkey() == null || req.amountMinor() == null || req.delivery() == null
                || req.delivery().kind() == null || req.currency() == null) {
            return Answer.error(HttpStatus.BAD_REQUEST, "a stall, an amount, a currency and a delivery are required");
        }
        // Customers and guests only (owner, 2026-10-28): a signed-in stall does not buy gifts here.
        // A role that cannot be checked is not assumed to be the permitted one.
        if (buyerPubkey != null) {
            BuyerRoleReader.Standing standing = buyerRoles.standingOf(buyerPubkey);
            if (standing == BuyerRoleReader.Standing.MERCHANT) {
                return Answer.error(HttpStatus.FORBIDDEN, STALL_BUYER);
            }
            if (standing != BuyerRoleReader.Standing.CUSTOMER) {
                return Answer.error(HttpStatus.SERVICE_UNAVAILABLE, BUYER_UNCHECKED);
            }
        }
        String stall = req.stallPubkey().trim().toLowerCase();
        if (!HEX64.matcher(stall).matches()) {
            return Answer.error(HttpStatus.BAD_REQUEST, "that is not a stall address");
        }
        if (req.amountMinor() <= 0) {
            return Answer.error(HttpStatus.BAD_REQUEST, "the amount must be more than zero");
        }
        if (req.amountMinor() > maxAmountMinor) {
            return Answer.error(HttpStatus.BAD_REQUEST, "that amount is too large for one voucher");
        }
        String message = req.message() == null ? null : req.message().trim();
        if (message != null && !message.isEmpty()) {
            if (message.length() > MESSAGE_MAX) {
                return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, "Keep the message to 280 characters.");
            }
            if (message.contains("<") || message.contains(">")) {
                return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, "The message must be plain text.");
            }
            if (URLISH.matcher(message).find()) {
                return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, MESSAGE_LINKS);
            }
        } else {
            message = null;
        }
        String from = req.from() == null || req.from().isBlank() ? null : req.from().trim();
        if (from != null && (from.length() > FROM_MAX || from.contains("<") || URLISH.matcher(from).find())) {
            return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, "Keep the name to 80 characters, plain text.");
        }

        // A gift is always for someone else (owner, 2026-10-29): "to myself" is the wallet's Buy page.
        if (PurchaseDraft.SELF.equalsIgnoreCase(req.delivery().kind().trim())) {
            return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, CHOOSE_RECIPIENT);
        }
        if (!enabledKinds.contains(req.delivery().kind().trim().toLowerCase())) {
            return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, KIND_NOT_YET);
        }
        Optional<String> givenEmail = Optional.ofNullable(req.buyerEmail()).map(String::trim)
                .filter(e -> e.length() <= 320 && EMAIL.matcher(e).matches());
        if (givenEmail.isEmpty()) {
            return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, SENDER_EMAIL_REQUIRED);
        }
        String buyerEmail = givenEmail.orElse(null);

        // Stall checks: the same refusals, in the same order, as a wallet card purchase.
        Optional<Answer> refused = stallRefusal(stall, req.currency(), req.amountMinor());
        if (refused.isPresent()) {
            return refused.get();
        }

        PurchaseDraft d = new PurchaseDraft();
        d.setId(UUID.randomUUID());
        d.setStallPubkey(stall);
        d.setStallHandle(req.stallHandle() == null ? null : req.stallHandle().trim().toLowerCase());
        d.setAmountMinor(req.amountMinor());
        d.setCurrency(req.currency().trim().toUpperCase());
        d.setTermsVersion(req.termsVersion());
        d.setMessage(message);
        d.setSenderName(from);
        d.setBuyerPubkey(buyerPubkey);
        d.setBuyerEmail(buyerEmail);

        // #410 code gifts: absent is a voucher, exactly as before. A code is sold only for a stall
        // whose signed record carries a valid online_shop, and S is PINNED here: the stall can move
        // its shop later, the gift will not.
        String gift = req.gift() == null || req.gift().isBlank() ? null : req.gift().trim().toLowerCase();
        if (gift != null) {
            if (!PurchaseDraft.CODE.equals(gift)) {
                return Answer.error(HttpStatus.BAD_REQUEST, "unknown gift");
            }
            if (!codeGifts) {
                return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, KIND_NOT_YET);
            }
            if (!PurchaseDraft.EMAIL.equals(req.delivery().kind().trim().toLowerCase())) {
                return Answer.error(HttpStatus.BAD_REQUEST, "a code gift is sent by email");
            }
            Optional<BuyerRoleReader.OnlineShop> shop = onlineShops.apply(stall);
            // #639: a code gift only to a self-hosted shop plugin (the shop holds S). Shopify keeps S
            // on Imani's servers and an unknown platform is not trusted: both refused, fail closed.
            if (shop.isEmpty() || !codeGiftable(shop.get())) {
                return Answer.error(HttpStatus.CONFLICT, SHOP_UNAVAILABLE);
            }
            // #378: the shop must check out in the currency the buyer's card is charged in (the
            // stall's, checked by stallRefusal above). Unknown refuses: the same neutral wording.
            if (!shop.get().checksOutIn(d.getCurrency())) {
                return Answer.error(HttpStatus.CONFLICT, SHOP_UNAVAILABLE);
            }
            d.setGiftKind(PurchaseDraft.CODE);
            d.setShopKey(shop.get().redeemKey());
            d.setShopUrl(shop.get().url());
        }

        Delivery delivery = req.delivery();
        String kind = delivery.kind().trim().toLowerCase();
        String refund = delivery.refundPubkey() == null ? null : delivery.refundPubkey().trim().toLowerCase();
        switch (kind) {
            case PurchaseDraft.HANDLE -> {
                if (refund == null || !HEX64.matcher(refund).matches()) {
                    return Answer.error(HttpStatus.BAD_REQUEST, "a refund key is required");
                }
                String handle = delivery.handle() == null ? "" : delivery.handle().trim().toLowerCase().replaceFirst("^@", "");
                if (!NIP05.matcher(handle).matches()) {
                    return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, HANDLE_NOT_FOUND);
                }
                // Re-resolved HERE and pinned: the handle can move later, the gift will not (§Edge cases).
                Optional<String> pubkey = handles.resolve(handle).map(String::toLowerCase).filter(p -> HEX64.matcher(p).matches());
                if (pubkey.isEmpty()) {
                    return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, HANDLE_NOT_FOUND);
                }
                if (pubkey.get().equals(stall)) {
                    return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, HANDLE_IS_STALL);
                }
                d.setDeliveryKind(PurchaseDraft.HANDLE);
                d.setRecipientPubkey(pubkey.get());
                d.setRefundPubkey(refund);
            }
            case PurchaseDraft.EMAIL -> {
                if (refund == null || !HEX64.matcher(refund).matches()) {
                    return Answer.error(HttpStatus.BAD_REQUEST, "a refund key is required");
                }
                // Contract §2: a code's refund key R is fresh per code, never an identity key and never S.
                if (gift != null && (refund.equals(buyerPubkey) || refund.equals(d.getShopKey()) || refund.equals(stall))) {
                    return Answer.error(HttpStatus.BAD_REQUEST, "a code gift needs its own refund key");
                }
                String email = delivery.email() == null ? "" : delivery.email().trim();
                var m = EMAIL.matcher(email);
                if (email.length() > 254 || !m.matches()) {
                    return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, "Enter an email address.");
                }
                if (!perRecipient.tryAcquire("rcpt:" + email.toLowerCase())) {
                    return Answer.error(HttpStatus.TOO_MANY_REQUESTS, RATE_LIMITED);
                }
                if (!mail.acceptsMail(m.group(1).toLowerCase())) {
                    return Answer.error(HttpStatus.UNPROCESSABLE_ENTITY, EMAIL_UNDELIVERABLE);
                }
                String sealed = delivery.sealed();
                String link = delivery.linkPubkey();
                boolean hasSeal = sealed != null && !sealed.isBlank();
                boolean hasLink = link != null && !link.isBlank();
                // Exactly one: v1 seals the link secret to the issuer, v2 (item 14) sends only its public key.
                if (hasSeal == hasLink) {
                    return Answer.error(HttpStatus.BAD_REQUEST, "the gift's link is missing");
                }
                if (hasSeal) {
                    if (sealed.length() > 2048 || !sealed.startsWith("v1.")) {
                        return Answer.error(HttpStatus.BAD_REQUEST, "the gift's sealed link is missing");
                    }
                    d.setSealedSecret(sealed);
                } else {
                    // L must be a well-formed x-only key, and never the refund key (a lock R could open alone).
                    if (!HEX64.matcher(link).matches() || link.equals(refund) || !isXOnlyKey(link)) {
                        return Answer.error(HttpStatus.BAD_REQUEST, "the gift's link key is malformed");
                    }
                    String half = delivery.mailHalf();
                    if (half != null && !HALF.matcher(half).matches()) {
                        return Answer.error(HttpStatus.BAD_REQUEST, "the gift's link is malformed");
                    }
                    d.setLinkPubkey(link);
                    d.setMailHalf(half);
                }
                d.setDeliveryKind(PurchaseDraft.EMAIL);
                d.setRecipientEmail(email);
                d.setRefundPubkey(refund);
            }
            default -> {
                return Answer.error(HttpStatus.BAD_REQUEST, "unknown delivery");
            }
        }
        Instant now = clock.instant();
        d.setCreatedAt(now);
        if (PurchaseDraft.CODE.equals(d.getGiftKind())) {
            // x is pinned now, from the stall's signed validity: the review page, the buyer's email and
            // the issuer's lock all name this one date. Unreadable stops the draft (fail closed).
            java.util.OptionalInt validity = stallValidity.apply(stall);
            if (validity.isEmpty()) {
                return Answer.error(HttpStatus.SERVICE_UNAVAILABLE, CARD_SALES_UNAVAILABLE);
            }
            d.setCodeExpiresAt(codeExpiry(d, validity.getAsInt()).getEpochSecond());
        }
        d.setExpiresAt(now.plus(DRAFT_TTL));
        drafts.save(d);
        log.info("Gift draft {} created for stall {} ({} {}, {})", d.getId(), stall, d.getAmountMinor(), d.getCurrency(), d.getDeliveryKind());
        return new Answer(HttpStatus.CREATED, view(d));
    }

    // ─── read / invalidate ──────────────────────────────────────────────────

    public Answer get(UUID id) {
        Optional<PurchaseDraft> found = drafts.findById(id);
        if (found.isEmpty()) {
            return Answer.error(HttpStatus.NOT_FOUND, "no such gift");
        }
        PurchaseDraft d = found.get();
        // A paid draft stays readable for the return page; an unpaid one only until it expires.
        if (d.getConsumedAt() == null && d.getCheckoutSessionId() == null && d.isExpired(clock.instant())) {
            return Answer.error(HttpStatus.GONE, DRAFT_EXPIRED);
        }
        return new Answer(HttpStatus.OK, view(d));
    }

    public Answer invalidate(UUID id) {
        drafts.findById(id).ifPresent(d -> {
            if (d.getInvalidatedAt() == null && d.getCheckoutSessionId() == null) {
                d.setInvalidatedAt(clock.instant());
                drafts.save(d);
            }
        });
        return new Answer(HttpStatus.NO_CONTENT, null);
    }

    // ─── pay ────────────────────────────────────────────────────────────────

    /**
     * One Checkout Session per draft (G-R6). A second Pay, a refresh or a second tab answers the
     * same session URL; two racing calls are settled by the draft's version and the Stripe
     * idempotency key, which is derived from the draft id.
     */
    public Answer pay(UUID id) {
        return pay(id, null);
    }

    /**
     * @param returnLink the guest's {@code <wallet>/gift-return#r=<hex>}: required for a guest
     *     handle/email gift, mailed once, then forgotten. Never stored, logged or echoed.
     */
    public Answer pay(UUID id, String returnLink) {
        return pay(id, returnLink, null);
    }

    /**
     * @param refundProof item 14: a Schnorr signature by R over
     *     {@code sha256("imani-gift-refund|" + draftId + "|" + refundPubkey)}, hex. Proves the buyer holds
     *     R without sending it. When present the return link is not read, and the buyer's email is a
     *     notice with no secret.
     */
    public Answer pay(UUID id, String returnLink, String refundProof) {
        Optional<PurchaseDraft> found = drafts.findById(id);
        if (found.isEmpty()) {
            return Answer.error(HttpStatus.NOT_FOUND, "no such gift");
        }
        PurchaseDraft d = found.get();
        if (d.getCheckoutUrl() != null) {
            return new Answer(HttpStatus.OK, Map.of("checkoutUrl", d.getCheckoutUrl(), "reference", d.getId().toString()));
        }
        if (d.getInvalidatedAt() != null) {
            return Answer.error(HttpStatus.CONFLICT, DRAFT_INVALIDATED);
        }
        if (d.isExpired(clock.instant())) {
            return Answer.error(HttpStatus.GONE, DRAFT_EXPIRED);
        }
        Optional<Answer> refused = stallRefusal(d.getStallPubkey(), d.getCurrency(), d.getAmountMinor());
        if (refused.isPresent()) {
            return refused.get();
        }
        // The shop must still be there, with the same S, when the buyer pays (spec §1).
        if (PurchaseDraft.CODE.equals(d.getGiftKind())) {
            Optional<BuyerRoleReader.OnlineShop> shop = codeGifts ? onlineShops.apply(d.getStallPubkey()) : Optional.empty();
            if (shop.isEmpty() || !codeGiftable(shop.get()) || !shop.get().redeemKey().equals(d.getShopKey())
                    || !shop.get().checksOutIn(d.getCurrency())) {
                return Answer.error(HttpStatus.CONFLICT, SHOP_CHANGED);
            }
        }
        Optional<Answer> unmailed = mailReturnLinkIfGuest(d, returnLink, refundProof);
        if (unmailed.isPresent()) {
            return unmailed.get();
        }
        ConnectedStripeAccount account = accounts.findByMerchantPubkey(d.getStallPubkey()).orElseThrow();

        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("draft_id", d.getId().toString());
        // Back-compat for a self purchase: the issuer already knows buyer_pubkey. A pubkey is not
        // personal data in the sense of G9 (it is the buyer's own wallet), and only for "self".
        if (PurchaseDraft.SELF.equals(d.getDeliveryKind())) {
            metadata.put("buyer_pubkey", d.getRecipientPubkey());
        }
        String success = returnUrl == null ? null : returnUrl + "?draft=" + d.getId() + "&session={CHECKOUT_SESSION_ID}";
        String cancel = returnUrl == null ? null : returnUrl + "?draft=" + d.getId() + "&cancelled=1";
        StripeCheckoutSession session;
        try {
            session = checkout.createPurchaseSession(d.getId().toString(), Math.toIntExact(d.getAmountMinor()),
                    PurchaseDraft.CODE.equals(d.getGiftKind()) ? "Shop code" : "Voucher",
                    account.getDefaultCurrency(), account.getStripeAccountId(), null, metadata, success, cancel);
        } catch (xyz.tcheeric.payment.adapter.stripe.gateway.exception.StripeCheckoutCreationException e) {
            log.warn("Could not start checkout for gift draft {}: {}", d.getId(), e.getMessage());
            return e.isStripeUnavailable()
                    ? Answer.error(HttpStatus.SERVICE_UNAVAILABLE, "card payments are briefly unavailable, try again")
                    : Answer.error(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        d.setCheckoutSessionId(session.getSessionId());
        d.setCheckoutUrl(session.getSessionUrl());
        try {
            drafts.save(d);
        } catch (ObjectOptimisticLockingFailureException raced) {
            // The other click won and stored its session (Stripe's idempotency key made it the same one).
            PurchaseDraft winner = drafts.findById(id).orElseThrow();
            if (winner.getCheckoutUrl() != null) {
                return new Answer(HttpStatus.OK, Map.of("checkoutUrl", winner.getCheckoutUrl(), "reference", id.toString()));
            }
            throw raced;
        }
        log.info("Gift draft {} checkout started for stall {}", d.getId(), d.getStallPubkey());
        return new Answer(HttpStatus.OK, Map.of("checkoutUrl", session.getSessionUrl(), "reference", d.getId().toString()));
    }

    private Optional<Answer> mailReturnLinkIfGuest(PurchaseDraft d, String returnLink, String refundProof) {
        if (!needsReturnLink(d)) {
            return Optional.empty();
        }
        if (returnLinkMailer == null || walletOrigin == null) {
            return Optional.of(Answer.error(HttpStatus.SERVICE_UNAVAILABLE, RETURN_LINK_UNAVAILABLE));
        }
        boolean proved = refundProof != null;
        if (proved) {
            // Item 14: R never travels. The buyer proves it holds R for THIS draft, and saved it itself.
            if (!refundProofMatches(refundProof, d.getId(), d.getRefundPubkey())) {
                return Optional.of(Answer.error(HttpStatus.BAD_REQUEST, REFUND_PROOF_INVALID));
            }
        } else {
            if (returnLink == null || returnLink.isBlank()) {
                return Optional.of(Answer.error(HttpStatus.BAD_REQUEST, RETURN_LINK_REQUIRED));
            }
            if (returnLinkForward == ReturnLinkForward.REFUSE) {
                return Optional.of(Answer.error(HttpStatus.BAD_REQUEST, RETURN_LINK_RETIRED));
            }
            if (!returnLinkMatches(returnLink.trim(), d.getRefundPubkey())) {
                return Optional.of(Answer.error(HttpStatus.BAD_REQUEST, RETURN_LINK_INVALID));
            }
            if (returnLinkForward == ReturnLinkForward.LOG) {
                log.warn("Gift draft {} paid with a return link carrying R (GIFTING_RETURN_LINK_FORWARD=log)", d.getId());
            }
        }
        Map<String, String> fields = new LinkedHashMap<>();
        // The stall's own name, as the gifting page shows it; never its handle or key.
        fields.put("stall", stallNames.apply(d.getStallPubkey()).orElse("the stall"));
        // G17: the claim-by date and (C) the expiry the voucher keeps if it comes back. Read from the
        // stall's signed record; unreadable stops the purchase, as a wrong date in the email would mislead.
        java.util.OptionalInt validity = stallValidity.apply(d.getStallPubkey());
        if (validity.isEmpty()) {
            return Optional.of(Answer.error(HttpStatus.SERVICE_UNAVAILABLE, CARD_SALES_UNAVAILABLE));
        }
        boolean code = PurchaseDraft.CODE.equals(d.getGiftKind());
        if (code) {
            // No take-back (owner, 2026-11-05): the link only receives what is unspent at expiry.
            // The issuer sets x at mint; this is the date it aims for, never later than the real one.
            fields.put("expiresOn", CLAIM_BY_FORMAT.format(Instant.ofEpochSecond(d.getCodeExpiresAt())));
        } else {
            fields.put("claimBy", CLAIM_BY_FORMAT.format(claimBy(d, validity.getAsInt())));
            fields.put("spendBy", validity.getAsInt() <= 0
                    ? "the voucher doesn't expire"
                    : "spend it by " + CLAIM_BY_FORMAT.format(d.getCreatedAt().plus(Duration.ofDays(validity.getAsInt()))));
        }
        String template;
        if (proved) {
            template = code ? ReturnLinkMailer.CODE_NOTICE_TEMPLATE : ReturnLinkMailer.NOTICE_TEMPLATE;
        } else {
            fields.put("returnUrl", returnLink.trim());
            template = code ? ReturnLinkMailer.CODE_TEMPLATE : ReturnLinkMailer.TEMPLATE;
        }
        if (!returnLinkMailer.send(d.getBuyerEmail(), d.getId() + ":return-link", fields, template)) {
            log.warn("Gift draft {} not charged: the return-link email was not accepted", d.getId());
            return Optional.of(Answer.error(HttpStatus.SERVICE_UNAVAILABLE, RETURN_LINK_UNSENT));
        }
        return Optional.empty();
    }

    private static boolean needsReturnLink(PurchaseDraft d) {
        // A code gift's R is fresh for every buyer, signed in or not (owner, 2026-11-05), so every
        // code buyer gets the return link: it is the only place R lives.
        return PurchaseDraft.CODE.equals(d.getGiftKind())
                || (d.getBuyerPubkey() == null && !PurchaseDraft.SELF.equals(d.getDeliveryKind()));
    }

    /** The most a code's x may be: the store's 30-day lock window, less a day of slack, inside the coupon's life. */
    public static final int CODE_WINDOW_DAYS = 29;

    /**
     * x for a code gift: min(29 days, validity - 2 days) from the draft's creation. Inside the gateway's
     * lock window (at most 30 days ahead, a day before the coupon's expiry) for a mint up to a day late.
     */
    static Instant codeExpiry(PurchaseDraft d, int validityDays) {
        Duration w = Duration.ofDays(CODE_WINDOW_DAYS);
        if (validityDays > 0) {
            Duration cap = Duration.ofDays(validityDays).minusDays(2);
            if (cap.compareTo(w) < 0) {
                w = cap;
            }
        }
        return d.getCreatedAt().plus(w);
    }

    /**
     * The end of the claim window as the buyer is told it: creation + {@link #claimWindow(int)}. The
     * issuer measures from its first mint, a little later, so the real date is never earlier than this.
     */
    static Instant claimBy(PurchaseDraft d, int validityDays) {
        return d.getCreatedAt().plus(claimWindow(validityDays));
    }

    /** G17: min(half the validity, {@link #CLAIM_WINDOW_DAYS}); a voucher that never expires gets the cap. */
    static Duration claimWindow(int validityDays) {
        Duration cap = Duration.ofDays(CLAIM_WINDOW_DAYS);
        if (validityDays <= 0) {
            return cap;
        }
        Duration half = Duration.ofDays(validityDays).dividedBy(2);
        return half.compareTo(cap) < 0 ? half : cap;
    }

    /** Item 14: a BIP-340 signature by the draft's refund key over this draft's take-back statement. */
    static boolean refundProofMatches(String proof, UUID draftId, String refundPubkey) {
        if (proof == null || !SIG_HEX.matcher(proof).matches() || refundPubkey == null || !HEX64.matcher(refundPubkey).matches()) {
            return false;
        }
        try {
            byte[] msg = java.security.MessageDigest.getInstance("SHA-256").digest(
                    ("imani-gift-refund|" + draftId + "|" + refundPubkey).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return nostr.crypto.schnorr.Schnorr.verify(msg, java.util.HexFormat.of().parseHex(refundPubkey),
                    java.util.HexFormat.of().parseHex(proof));
        } catch (Exception notASignature) {
            return false;
        }
    }

    /** True when {@code hex} is the x coordinate of a point on secp256k1 (BIP-340 lift_x). */
    static boolean isXOnlyKey(String hex) {
        try {
            java.math.BigInteger p = new java.math.BigInteger("fffffffffffffffffffffffffffffffffffffffffffffffffffffffefffffc2f", 16);
            java.math.BigInteger x = new java.math.BigInteger(hex, 16);
            if (x.signum() == 0 || x.compareTo(p) >= 0) {
                return false;
            }
            java.math.BigInteger c = x.modPow(java.math.BigInteger.valueOf(3), p).add(java.math.BigInteger.valueOf(7)).mod(p);
            java.math.BigInteger y = c.modPow(p.add(java.math.BigInteger.ONE).shiftRight(2), p);
            return y.modPow(java.math.BigInteger.TWO, p).equals(c);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean returnLinkMatches(String link, String refundPubkey) {
        String prefix = walletOrigin + "/gift-return#r=";
        if (!link.startsWith(prefix)) {
            return false;
        }
        String secret = link.substring(prefix.length());
        if (!HEX64.matcher(secret).matches() || refundPubkey == null) {
            return false;
        }
        try {
            byte[] pub = nostr.crypto.schnorr.Schnorr.genPubKey(java.util.HexFormat.of().parseHex(secret));
            return java.util.HexFormat.of().formatHex(pub).equals(refundPubkey);
        } catch (Exception notAKey) {
            return false;
        }
    }

    /**
     * The checks every wallet card purchase makes, plus the draft's own currency against the stall's.
     * Readiness is asked for this amount, so a Free plan stall without the allowance left for it is
     * refused before the buyer pays (gateway-customer#317 follow-up), at draft and again at pay.
     */
    private Optional<Answer> stallRefusal(String stall, String currency, long amountMinor) {
        Optional<ConnectedStripeAccount> found = accounts.findByMerchantPubkey(stall);
        if (found.isEmpty()) {
            return Optional.of(Answer.error(HttpStatus.NOT_FOUND, NOT_A_STALL_TAKING_CARDS));
        }
        ConnectedStripeAccount account = found.get();
        if (!account.isChargesEnabled()) {
            return Optional.of(Answer.error(HttpStatus.CONFLICT, CHARGES_DISABLED));
        }
        String stallCurrency = account.getDefaultCurrency();
        if (stallCurrency == null || stallCurrency.isBlank()) {
            return Optional.of(Answer.error(HttpStatus.CONFLICT, "this stall has no currency configured"));
        }
        if (!stallCurrency.trim().equalsIgnoreCase(currency.trim())) {
            return Optional.of(Answer.error(HttpStatus.CONFLICT, STALL_TERMS_CHANGED));
        }
        StallReadinessClient.Readiness ready = readiness.checkSale(stall, stallCurrency, amountMinor);
        if (ready.state() == StallReadinessClient.State.NOT_READY) {
            if (StallReadinessClient.isSalesLimit(ready.reason())) {
                return Optional.of(Answer.error(HttpStatus.CONFLICT,
                        xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseCheckoutController
                                .salesLimitMessage(ready.reason())));
            }
            if (StallReadinessClient.NOT_IN_PLAN.equals(ready.reason())) {
                return Optional.of(Answer.error(HttpStatus.CONFLICT,
                        xyz.tcheeric.payment.adapter.stripe.webhook.purchase.PurchaseCheckoutController.NOT_IN_PLAN));
            }
            return Optional.of(Answer.error(HttpStatus.CONFLICT, STALL_NOT_READY));
        }
        if (ready.state() != StallReadinessClient.State.READY) {
            return Optional.of(Answer.error(HttpStatus.SERVICE_UNAVAILABLE, CARD_SALES_UNAVAILABLE));
        }
        return Optional.empty();
    }

    /** What the gifting page sees: never the sealed secret, never the buyer's email. */
    static Map<String, Object> view(PurchaseDraft d) {
        Map<String, Object> delivery = new LinkedHashMap<>();
        delivery.put("kind", d.getDeliveryKind());
        if (d.getRecipientPubkey() != null) {
            delivery.put("recipientPubkey", d.getRecipientPubkey());
        }
        if (d.getRecipientEmail() != null) {
            delivery.put("email", d.getRecipientEmail());
        }
        if (d.getRefundPubkey() != null) {
            delivery.put("refundPubkey", d.getRefundPubkey());
        }
        delivery.put("claimWindowDays", CLAIM_WINDOW_DAYS);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draftId", d.getId().toString());
        out.put("expiresAt", d.getExpiresAt().toString());
        out.put("stallPubkey", d.getStallPubkey());
        out.put("amountMinor", d.getAmountMinor());
        out.put("currency", d.getCurrency());
        out.put("delivery", delivery);
        // Echoed so the page refuses a draft that is not the kind it asked for (draftMatches).
        out.put("gift", PurchaseDraft.CODE.equals(d.getGiftKind()) ? PurchaseDraft.CODE : "voucher");
        if (d.getShopUrl() != null) {
            out.put("shopUrl", d.getShopUrl());
        }
        if (d.getCodeExpiresAt() != null) {
            out.put("codeExpiresAt", d.getCodeExpiresAt());
        }
        if (d.getMessage() != null) {
            out.put("message", d.getMessage());
        }
        if (d.getSenderName() != null) {
            out.put("from", d.getSenderName());
        }
        out.put("paid", d.getConsumedAt() != null);
        return out;
    }
}
