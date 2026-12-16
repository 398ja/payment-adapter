package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.gifting.Nip98Verifier;

/**
 * Refund and dispute state of card purchases, read-only (imani-wallet#277, payment-adapter#265).
 *
 * <p>Deliberately NOT under {@code /api/v1/purchases}: that prefix is the issuer's, behind
 * {@code PURCHASE_API_TOKEN}, which can claim, discharge and fail every purchase. Nothing here
 * accepts that token, and nothing here writes. Two readers, two credentials:
 *
 * <ul>
 *   <li><b>A stall</b>, for its own sales: {@code GET /stall/{stallPubkey}} with a NIP-98
 *       {@code Authorization: Nostr ...} event signed BY that stall key, for this exact URL and
 *       {@code GET}, within 60 s. Another key, a stale event or a different URL is 401/403. The
 *       signed {@code u} must be one of {@code purchase.state.public-origins} plus the path, so a
 *       proof made for another service is not replayable here.</li>
 *   <li><b>The gateway's redeem guard</b>, by the processor reference a delegated warrant carries
 *       (a Stripe {@code pi_} or a PayPal capture id, {@link ProcessorReference}):
 *       {@code GET /ref/{pi}} with {@code Authorization: Bearer <purchase.state.read-token>}. A
 *       separate, read-only credential. Unset, or equal to the issuer's or operator's token, refuses
 *       every call (503): a gateway must never end up holding the issuer's power.</li>
 *   <li><b>The support console</b> (ADR 0021, ticket 68): {@code GET /ref/{ref}} and
 *       {@code GET /voucher/{voucherId}} with {@code Authorization: Bearer
 *       <purchase.state.console-token>}. Unset, or equal to the issuer's, operator's or read token,
 *       refuses every console call (503), so the console never shares a credential with a writer
 *       or with the gateway.</li>
 *   <li><b>A voucher's holder</b> (payment-adapter#366): {@code GET /holder/{ref}} with a NIP-98
 *       event signed by the purchase's recipient key (the buyer's, or the gift recipient's), for this
 *       exact URL and {@code GET}. Any other signer, or a purchase with no recipient key (claim-link
 *       delivery), reads 404, the same as an unknown ref. Unsigned reads are accepted only until
 *       {@code purchase.state.holder.legacy-until}, for wallets older than the signing release.</li>
 * </ul>
 *
 * <p>PayPal purchases live in {@code stripe_purchase} too (V23, {@code processor = 'paypal'}) with
 * the capture id in {@code payment_intent_id}, so a capture id resolves through {@code /ref} and its
 * voucher id is that row's {@code voucher_id}, as for Stripe.
 */
@Slf4j
@RestController
@RequestMapping(PurchaseStateController.PREFIX)
public class PurchaseStateController {

    public static final String PREFIX = "/api/v1/purchase-state";
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern UUID_SHAPE = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern VOUCHER_TOKEN_SHAPE = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final StripePurchaseRepository purchases;
    private final Nip98Verifier nip98;
    private final List<String> publicOrigins;
    private final byte[] readToken;
    private final byte[] consoleToken;
    /** Default end of unsigned holder reads (payment-adapter#366): six weeks after the rc3 wallet. */
    public static final Instant DEFAULT_HOLDER_LEGACY_UNTIL = Instant.parse("2027-01-31T00:00:00Z");
    private Instant holderLegacyUntil = DEFAULT_HOLDER_LEGACY_UNTIL;
    private java.time.Clock clock = java.time.Clock.systemUTC();
    /** Holder-read NIP-98 ids already answered: an exact replay is a 401, like the other NIP-98 routes. */
    private SeenEventIds holderSeen = new SeenEventIds(clock);
    private final xyz.tcheeric.payment.adapter.stripe.webhook.gifting.RateLimiter holderLimit =
            new xyz.tcheeric.payment.adapter.stripe.webhook.gifting.RateLimiter(30, 0.5, java.time.Clock.systemUTC());

    @org.springframework.beans.factory.annotation.Autowired
    public PurchaseStateController(StripePurchaseRepository purchases,
            @org.springframework.beans.factory.annotation.Value("${purchase.state.public-origins:}") List<String> publicOrigins,
            @org.springframework.beans.factory.annotation.Value("${purchase.state.read-token:}") String readToken,
            @org.springframework.beans.factory.annotation.Value("${purchase.api.token:}") String issuerToken,
            @org.springframework.beans.factory.annotation.Value("${purchase.operator.token:}") String operatorToken,
            @org.springframework.beans.factory.annotation.Value("${purchase.state.console-token:}") String consoleToken,
            @org.springframework.beans.factory.annotation.Value("${purchase.state.holder.legacy-until:2027-01-31T00:00:00Z}")
            String holderLegacyUntil) {
        this(purchases, new Nip98Verifier(), publicOrigins, new Credentials(readToken, consoleToken, issuerToken,
                operatorToken));
        holderLegacyUntil(holderLegacyUntil == null || holderLegacyUntil.isBlank() ? null
                : Instant.parse(holderLegacyUntil.trim()), java.time.Clock.systemUTC());
    }

    /**
     * Until when an unsigned holder read is still answered (payment-adapter#366), and the clock that
     * decides it. {@code null} closes it now: every holder read must be signed.
     */
    public PurchaseStateController holderLegacyUntil(Instant until, java.time.Clock clock) {
        this.holderLegacyUntil = until;
        this.clock = clock;
        this.holderSeen = new SeenEventIds(clock);
        if (until == null) {
            log.info("Unsigned holder purchase-state reads are closed; {}/holder/* needs NIP-98", PREFIX);
        } else {
            log.info("Unsigned holder purchase-state reads accepted until {} (payment-adapter#366)", until);
        }
        return this;
    }

    public PurchaseStateController(StripePurchaseRepository purchases, Nip98Verifier nip98,
            List<String> publicOrigins, Credentials credentials) {
        this.purchases = purchases;
        this.nip98 = nip98;
        this.publicOrigins = publicOrigins == null ? List.of()
                : publicOrigins.stream().map(String::trim).filter(o -> !o.isEmpty())
                        .map(o -> o.replaceAll("/+$", "")).toList();
        this.readToken = usableReadToken(credentials.read(), credentials.issuer(), credentials.operator());
        this.consoleToken = usableConsoleToken(credentials);
    }

    /** The tokens this controller accepts, and the writers' tokens neither may equal. */
    public record Credentials(String read, String console, String issuer, String operator) {
    }

    private static byte[] usableConsoleToken(Credentials c) {
        String console = c.console();
        if (console == null || console.isBlank()) {
            log.warn("No purchase state console token configured; console reads on {} will refuse every request",
                    PREFIX);
            return null;
        }
        if (console.equals(c.issuer()) || console.equals(c.operator()) || console.equals(c.read())) {
            log.warn("The purchase state console token equals the issuer's, operator's or read token; "
                    + "console reads on {} will refuse every request", PREFIX);
            return null;
        }
        return console.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] usableReadToken(String read, String issuer, String operator) {
        if (read == null || read.isBlank()) {
            log.warn("No purchase state read token configured; {}/ref/* will refuse every request", PREFIX);
            return null;
        }
        if (read.equals(issuer) || read.equals(operator)) {
            log.warn("The purchase state read token equals the issuer's or operator's; {}/ref/* will refuse every request",
                    PREFIX);
            return null;
        }
        return read.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * One stall's recent card purchases with their refund state, newest first (at most 200).
     *
     * @return 200 list, 400 malformed pubkey, 401 no or bad NIP-98, 403 signed by another key,
     *         503 no public origin configured
     */
    @GetMapping("/stall/{stallPubkey}")
    public ResponseEntity<?> byStall(@PathVariable String stallPubkey,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        String stall = stallPubkey == null ? "" : stallPubkey.toLowerCase(Locale.ROOT);
        if (!HEX64.matcher(stall).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "stall pubkey must be 64 hex characters"));
        }
        if (publicOrigins.isEmpty()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "purchase state is not configured"));
        }
        Optional<String> signer = signerFor(authorization, PREFIX + "/stall/" + stallPubkey);
        if (signer.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "NIP-98 authorization required"));
        }
        if (!signer.get().equalsIgnoreCase(stall)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "signed by another key"));
        }
        return ResponseEntity.ok(purchases.findTop200ByStallPubkeyOrderByCreatedAtDesc(stall).stream()
                .map(PurchaseState::of).toList());
    }

    /**
     * One purchase by its Stripe payment intent, for the gateway's redeem guard.
     *
     * @return 200 state, 400 not a processor ref, 401 wrong or no token, 404 unknown ref, 503 unconfigured
     */
    @GetMapping("/ref/{ref}")
    public ResponseEntity<?> byRef(@PathVariable String ref,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (readToken == null && consoleToken == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "no purchase state read or console token is configured"));
        }
        if (!bearerMatches(readToken, authorization) && !bearerMatches(consoleToken, authorization)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        if (!ProcessorReference.isWellFormed(ref)) {
            return ResponseEntity.badRequest().body(Map.of("error",
                    "ref must be a Stripe payment intent (pi_...) or a PayPal capture id"));
        }
        return purchases.findByPaymentIntentId(ref)
                .<ResponseEntity<?>>map(p -> ResponseEntity.ok(PurchaseState.of(p)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** A ref no purchase carries: the probe reads the store without touching a real purchase. */
    static final String READY_PROBE_REF = "pi_readiness_probe";

    /**
     * The gateways' card-backing readiness probe (payment-adapter#363), with the same read-only
     * {@code purchase.state.read-token} as {@code /ref}. Only that token: the console's is not the
     * gateway's credential. Reads the purchase store with a ref no purchase carries, so a 200 proves
     * the token, the route and the database together.
     *
     * @return 200 {@code {"ready":true}}, 401 wrong or no read token, 503 read token unconfigured or
     *         the purchase store cannot be read
     */
    @GetMapping("/ready")
    public ResponseEntity<?> ready(@RequestHeader(value = "Authorization", required = false) String authorization) {
        if (readToken == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ready", false, "error", "no purchase state read token is configured"));
        }
        if (!bearerMatches(readToken, authorization)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        try {
            purchases.findByPaymentIntentId(READY_PROBE_REF);
        } catch (RuntimeException e) {
            log.warn("purchase_state_ready_probe_store_unavailable error={}", e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ready", false, "error", "purchase store unavailable"));
        }
        return ResponseEntity.ok(Map.of("ready", true));
    }

    /**
     * One purchase by the voucher it was issued as, for the support console only.
     *
     * @return 200 state, 401 wrong or no token, 404 unknown voucher, 503 console token unconfigured
     */
    @GetMapping("/voucher/{voucherId}")
    public ResponseEntity<?> byVoucher(@PathVariable String voucherId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (consoleToken == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "purchase state console token is not configured"));
        }
        if (!bearerMatches(consoleToken, authorization)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return canonicalVoucherId(voucherId)
                .flatMap(purchases::findFirstByVoucherIdOrderByCreatedAtDesc)
                .<ResponseEntity<?>>map(p -> ResponseEntity.ok(PurchaseState.of(p)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * A voucher id as stored: a UUID in lower case, or an opaque token of at most 64
     * {@code [A-Za-z0-9_-]}. Anything else is empty, so it never reaches the repository.
     */
    static Optional<String> canonicalVoucherId(String voucherId) {
        if (voucherId == null) {
            return Optional.empty();
        }
        if (UUID_SHAPE.matcher(voucherId).matches()) {
            return Optional.of(voucherId.toLowerCase(Locale.ROOT));
        }
        return VOUCHER_TOKEN_SHAPE.matcher(voucherId).matches() ? Optional.of(voucherId) : Optional.empty();
    }

    private static boolean bearerMatches(byte[] expected, String authorization) {
        if (expected == null || authorization == null || !authorization.startsWith("Bearer ")) {
            return false;
        }
        return MessageDigest.isEqual(expected,
                authorization.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * What a voucher's HOLDER may know about its own payment (imani-wallet#277): status and amounts,
     * nothing else (no voucher id, no stall, no account). Rate limited per client address.
     *
     * <p>payment-adapter#366: the {@code pi_} is inside the voucher token, so anyone who ever saw the
     * token (a previous holder, a shared screenshot) could keep watching its payment. A read is now
     * signed with NIP-98 by the purchase's recipient key, for this URL and {@code GET}. A signed read by
     * any other key, of a purchase with no recipient key, of an unknown ref or of a malformed one all
     * answer 404, so the route tells nothing apart. A bad or missing signature is 401, except that until
     * {@code purchase.state.holder.legacy-until} an UNSIGNED read is answered as before, with
     * {@code Deprecation} and {@code Sunset} headers, so wallets older than the signing release keep
     * their badge during the rollout.
     */
    @GetMapping("/holder/{ref}")
    public ResponseEntity<?> forHolder(@PathVariable String ref,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            jakarta.servlet.http.HttpServletRequest http) {
        // Per client, not per edge: behind nginx the remote address is the proxy's, so the same
        // rule as gifting (first X-Forwarded-For hop) keeps one abuser from locking everyone out.
        String ip = http == null ? "unknown"
                : java.util.Objects.requireNonNullElse(
                        xyz.tcheeric.payment.adapter.stripe.webhook.gifting.GiftingController.clientIp(http), "unknown");
        if (!holderLimit.tryAcquire(ip)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        if (authorization == null || authorization.isBlank()) {
            return unsignedHolderRead(ref);
        }
        Optional<String> signer = signerFor(authorization, PREFIX + "/holder/" + ref);
        if (signer.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "NIP-98 authorization required"));
        }
        // Only a verified event is remembered, so a forged header cannot burn a real id.
        String eventId = eventId(authorization);
        if (eventId == null || !holderSeen.firstUse(eventId)) {
            log.info("purchase_state_holder_replay_refused");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "NIP-98 event already used"));
        }
        if (!ProcessorReference.isWellFormed(ref)) {
            return ResponseEntity.notFound().build();
        }
        return purchases.findByPaymentIntentId(ref)
                .filter(p -> p.getRecipientPubkey() != null && p.getRecipientPubkey().equalsIgnoreCase(signer.get()))
                .<ResponseEntity<?>>map(p -> ResponseEntity.ok(HolderState.of(PurchaseState.of(p))))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** The pre-#366 unsigned read, for tests and older callers. */
    public ResponseEntity<?> forHolder(String ref, jakarta.servlet.http.HttpServletRequest http) {
        return forHolder(ref, null, http);
    }

    private ResponseEntity<?> unsignedHolderRead(String ref) {
        Instant until = holderLegacyUntil;
        if (until == null || !clock.instant().isBefore(until)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "NIP-98 authorization required"));
        }
        log.info("purchase_state_holder_unsigned_read legacy_until={}", until);
        if (!ProcessorReference.isWellFormed(ref)) {
            return ResponseEntity.notFound().build();
        }
        String sunset = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
                .format(until.atZone(java.time.ZoneOffset.UTC));
        return purchases.findByPaymentIntentId(ref)
                .<ResponseEntity<?>>map(p -> ResponseEntity.ok().header("Deprecation", "true")
                        .header("Sunset", sunset).body(HolderState.of(PurchaseState.of(p))))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * The holder's view: no voucher id, ref, dispute detail or creation date. {@code dispute_status}
     * ({@code OPEN}, {@code WON}, {@code LOST} or null) is additive (imani-wallet#836 review): the wallet
     * confirms a dispute notice against it, so a forged "won" on a refunded voucher files nothing.
     */
    public record HolderState(Long paid_minor, String currency, long refunded_amount_minor, boolean disputed,
                              long backed_minor, String status, Instant reversed_at, boolean at_risk,
                              String dispute_status) {
        static HolderState of(PurchaseState s) {
            return new HolderState(s.paid_minor(), s.currency(), s.refunded_amount_minor(), s.disputed(),
                    s.backed_minor(), s.status(), s.reversed_at(), s.at_risk(), s.dispute_status());
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper EVENT_READER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** The id of an already verified NIP-98 header, or null. */
    private static String eventId(String authorization) {
        try {
            String id = EVENT_READER
                    .readTree(java.util.Base64.getDecoder().decode(authorization.substring(6).trim()))
                    .path("id").asText("");
            return HEX64.matcher(id.toLowerCase(java.util.Locale.ROOT)).matches() ? id : null;
        } catch (Exception e) {
            return null;
        }
    }

    private Optional<String> signerFor(String authorization, String path) {
        for (String origin : publicOrigins) {
            Optional<String> signer = nip98.verify(authorization, origin + path, "GET", null);
            if (signer.isPresent()) {
                return signer;
            }
        }
        return Optional.empty();
    }

    /**
     * A purchase's backing, in the terms #277 names. {@code backed_minor} is paid - refunded - the
     * disputed amount while a dispute is open or lost (#365); the whole purchase is held when the
     * dispute's amount is unknown. No Stripe account, charge or session id, and no buyer data.
     *
     * @param status {@code REFUNDED}, {@code PARTLY_REFUNDED}, {@code DISPUTED} or {@code PAID}
     * @param at_risk an open early fraud warning (payment-adapter#351). Additive: {@code status} and
     *                {@code backed_minor} are unchanged by it, so an older wallet reads exactly what it did
     */
    public record PurchaseState(
            String voucher_id,
            String ref,
            Long paid_minor,
            String currency,
            long refunded_amount_minor,
            boolean disputed,
            String dispute_status,
            Instant reversed_at,
            long backed_minor,
            String status,
            Instant created_at,
            boolean at_risk) {

        static PurchaseState of(StripePurchase p) {
            long paid = p.getAmountMinor() == null ? 0 : p.getAmountMinor();
            long refunded = p.getRefundedAmountMinor() == null ? 0 : Math.min(paid, p.getRefundedAmountMinor());
            long backed = Math.max(0, paid - refunded - heldByDispute(p, paid));
            String status;
            if (p.isDisputed()) {
                status = "DISPUTED";
            } else if (refunded > 0 && refunded >= paid) {
                status = "REFUNDED";
            } else if (refunded > 0) {
                status = "PARTLY_REFUNDED";
            } else {
                status = "PAID";
            }
            return new PurchaseState(p.getVoucherId(), p.getPaymentIntentId(), p.getAmountMinor(),
                    p.getCurrency() == null ? null : p.getCurrency().toLowerCase(Locale.ROOT), refunded,
                    p.isDisputed(), p.getDisputeStatus() == null ? null : p.getDisputeStatus().name(),
                    p.getReversedAt(), backed, status, p.getCreatedAt(),
                    !p.isDisputed() && refunded == 0 && p.hasOpenFraudWarning(Instant.now()));
        }

        /**
         * What an open or lost dispute holds back (#365): its amount, capped at paid, or the whole
         * purchase when the amount is unknown. Nothing once the dispute is won.
         */
        static long heldByDispute(StripePurchase p, long paid) {
            if (!p.isDisputed()) {
                return 0;
            }
            Long disputed = p.getDisputedAmountMinor();
            return disputed == null || disputed < 0 ? paid : Math.min(paid, disputed);
        }
    }
}
