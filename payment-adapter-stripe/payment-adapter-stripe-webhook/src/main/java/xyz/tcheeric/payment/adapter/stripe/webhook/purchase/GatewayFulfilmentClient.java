package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import nostr.crypto.schnorr.Schnorr;
import nostr.id.Identity;

/**
 * Asks the gateway whether a coupon was really issued.
 *
 * <p>One question, one boolean, and that narrowness is what keeps this from
 * being a coupon dependency. It learns no token, no recipient, no amount —
 * {@code VoucherFulfilmentController} deliberately returns none of those, so a
 * payments service asking this stays a payments service.
 *
 * <h2>Why a payments service asks at all</h2>
 *
 * <p>The alternative is trusting a self-reported discharge, and the whole of
 * {@code imani-woo} ADR 0009 is that fulfilment must be confirmed rather than
 * asserted. Recording an unverified claim would leave a customer who paid for
 * nothing looking, in the database, exactly like one who was served.
 *
 * <h2>The signing key, which is a new kind of secret here</h2>
 *
 * <p>The endpoint sits under {@code /api/v1/atomic}, which requires NIP-98, so
 * this service needs a key of its own. It is worth being precise about what
 * that key can do: it identifies this service and nothing more. It issues no
 * coupons, holds no stall's authority, and its loss lets an attacker ask the
 * gateway about payment request ids they already possess. That is a much
 * smaller secret than the Stripe platform key already living here.
 */
@Slf4j
public class GatewayFulfilmentClient {

    /** Matches the gateway's own floor: shorter ids are not capabilities. */
    private static final int MINIMUM_ID_LENGTH = 16;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** NIP-98's kind for an HTTP authorization event. */
    private static final int KIND_HTTP_AUTH = 27235;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String baseUrl;
    private final Identity identity;
    private final HttpClient http;
    private final Duration timeout;

    public GatewayFulfilmentClient(String baseUrl, String privateKeyHex, Duration timeout) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/$", "");
        this.identity = privateKeyHex == null || privateKeyHex.isBlank()
                ? null
                : Identity.create(privateKeyHex);
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /** Whether this client is configured enough to answer anything. */
    public boolean isEnabled() {
        return !baseUrl.isBlank() && identity != null;
    }

    /**
     * Was this payment request answered by a completed send?
     *
     * <p>Never throws. Every failure is {@link Fulfilment#UNKNOWN}, because a
     * thrown exception here would have to be interpreted by the caller, and the
     * likely interpretation — "not fulfilled" — is the one ADR 0009 forbids.
     */
    public Answer check(String paymentRequestId) {
        if (!isEnabled()) {
            // Unconfigured is unknown, not false. A deployment that forgot to
            // set this must not silently start discharging debts on trust.
            log.warn("Fulfilment verification is not configured; cannot confirm issuance");
            return new Answer(Fulfilment.UNKNOWN, null);
        }
        if (paymentRequestId == null || paymentRequestId.length() < MINIMUM_ID_LENGTH) {
            return new Answer(Fulfilment.UNKNOWN, null);
        }

        String url = baseUrl + "/api/v1/atomic/fulfilment/" + paymentRequestId;

        try {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(url))
                            .timeout(timeout)
                            .header("Authorization", authorization("GET", url))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                // A refusal is not an answer about the voucher. Treating a 401
                // as "not issued" would blame an issuer for our own misconfigured
                // credentials.
                log.warn("Fulfilment check for {} returned status {}",
                        truncate(paymentRequestId), response.statusCode());
                return new Answer(Fulfilment.UNKNOWN, null);
            }

            JsonNode body = MAPPER.readTree(response.body());
            return new Answer(
                    body.path("fulfilled").asBoolean(false) ? Fulfilment.FULFILLED : Fulfilment.NOT_FULFILLED,
                    text(body, "issuerId"),
                    text(body, "recipientPubkey"),
                    body.hasNonNull("amount") && body.get("amount").canConvertToLong()
                            ? body.get("amount").asLong() : null,
                    text(body, "unit"),
                    text(body, "reason"),
                    text(body, "creatorPubkey"),
                    voucherIds(body));
        } catch (Exception e) {
            // Unreachable means UNKNOWN. ADR 0009: a network problem never
            // discharges a debt and never accuses a merchant of not issuing.
            log.warn("Could not reach the gateway to confirm {}: {}",
                    truncate(paymentRequestId), e.getMessage());
            return new Answer(Fulfilment.UNKNOWN, null);
        }
    }

    /**
     * What the gateway said, in one round trip.
     *
     * <p>The issuer travels with the verdict rather than behind a second call,
     * because checking WHO issued is part of confirming fulfilment: a completed
     * send from some other stall does not discharge this stall's debt, and
     * ADR 0009 makes that check explicit.
     *
     * @param fulfilment the verdict, including the UNKNOWN that means "do not act"
     * @param issuerId      who the gateway says issued, or null when it did not say
     * @param creatorPubkey the key that registered the request's terms (imani-gateway-core#131,
     *                      fb2b76a), or null from a core that does not say. Registration is
     *                      first-writer-wins and open to any NIP-98 key, so the terms are only
     *                      this service's own when this is {@link #publicKeyHex()}.
     * @param voucherIds    the coupons core counted (imani-wallet#287), or null from a core that
     *                      does not name them; then the row's coupon cannot be pinned
     */
    public record Answer(Fulfilment fulfilment, String issuerId, String recipientPubkey,
                         Long amount, String unit, String reason, String creatorPubkey,
                         List<String> voucherIds) {

        /** The answer from a core before it named the counted coupons (imani-wallet#287). */
        public Answer(Fulfilment fulfilment, String issuerId, String recipientPubkey,
                      Long amount, String unit, String reason, String creatorPubkey) {
            this(fulfilment, issuerId, recipientPubkey, amount, unit, reason, creatorPubkey, null);
        }

        /** The two-fact answer, as a gateway older than imani-gateway-core#131 gives it. */
        public Answer(Fulfilment fulfilment, String issuerId) {
            this(fulfilment, issuerId, null, null, null, null, null);
        }

        /** The answer from a core with registration but before it named the registering key. */
        public Answer(Fulfilment fulfilment, String issuerId, String recipientPubkey,
                      Long amount, String unit, String reason) {
            this(fulfilment, issuerId, recipientPubkey, amount, unit, reason, null);
        }

        /** gateway-core#131's reason for a request nobody registered. */
        public boolean unregistered() {
            return "unregistered".equals(reason);
        }
    }

    /** What happened to a registration. */
    public enum Registration {
        /** 201: the terms are now bound to the request. */
        REGISTERED,
        /** 200: the same terms were already bound. Same as success. */
        ALREADY_REGISTERED,
        /** 409: different terms got there first. This request can never be confirmed for us. */
        CONFLICT,
        /** 404/405: a gateway older than imani-gateway-core#131. Logged; the flow carries on. */
        UNSUPPORTED,
        /** Not attempted or not answered: unconfigured, missing facts, unreachable, other status. */
        FAILED
    }

    /**
     * Bind a payment request to its terms (imani-gateway-core#131).
     *
     * <p>gateway-core counts a send towards a request only when it went to the
     * registered recipient, of the registered issuer and unit, and sends add up
     * to the registered amount. Without this, the GET answers "unregistered" and
     * nothing can be discharged. First writer wins, so calling this as soon as
     * the id exists is what stops anyone else pricing it.
     *
     * <p>Never throws. A gateway from before #131 has no PUT, and that must not
     * stop a purchase being recorded: 404/405 is logged and reported as
     * {@link Registration#UNSUPPORTED}.
     *
     * @param amount minor units of {@code unit}
     */
    public Registration register(String paymentRequestId, String recipientPubkey, String issuerId,
                                 long amount, String unit) {
        if (!isEnabled() || paymentRequestId == null || paymentRequestId.length() < MINIMUM_ID_LENGTH
                || recipientPubkey == null || issuerId == null || unit == null || amount <= 0) {
            return Registration.FAILED;
        }

        String url = baseUrl + "/api/v1/atomic/fulfilment/" + paymentRequestId;

        try {
            com.fasterxml.jackson.databind.node.ObjectNode terms = MAPPER.createObjectNode();
            terms.put("recipientPubkey", recipientPubkey);
            terms.put("issuerId", issuerId);
            terms.put("amount", amount);
            terms.put("unit", unit);
            byte[] body = MAPPER.writeValueAsBytes(terms);

            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(url))
                            .timeout(timeout)
                            .header("Content-Type", "application/json")
                            .header("Authorization", authorization("PUT", url, body))
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            return switch (response.statusCode()) {
                case 201 -> Registration.REGISTERED;
                case 200 -> Registration.ALREADY_REGISTERED;
                case 409 -> {
                    log.warn("Payment request {} was registered with other terms first", truncate(paymentRequestId));
                    yield Registration.CONFLICT;
                }
                case 404, 405 -> {
                    log.warn("Gateway has no fulfilment registration (HTTP {}); {} will need a manual check",
                            response.statusCode(), truncate(paymentRequestId));
                    yield Registration.UNSUPPORTED;
                }
                default -> {
                    log.warn("Registering {} returned status {}", truncate(paymentRequestId), response.statusCode());
                    yield Registration.FAILED;
                }
            };
        } catch (Exception e) {
            log.warn("Could not reach the gateway to register {}: {}", truncate(paymentRequestId), e.getMessage());
            return Registration.FAILED;
        }
    }

    /** What core said to a locked-gift receipt (imani-wallet#410 G14). */
    public enum LockedGift {
        /** 201/200: core read the coupon's own token and recorded it. Ask the verdict again. */
        RECORDED,
        /** 422/409: core read it and refused: not this stall's, not locked as asked, or another request's. */
        REFUSED,
        /** Anything else, a core without the endpoint included: nothing learned, retry later. */
        UNAVAILABLE
    }

    /**
     * Ask core to record that a LOCKED GIFT answers this request (imani-gateway-core, locked-gift).
     *
     * <p>Not a claim core believes: it names only the coupon. Core reads that coupon's token from
     * gateway-customer itself and records it only when every proof is the mint's, the stall's, and
     * locked with this request's registered recipient (the buyer's refund key R) as its refund
     * key. Only the request's creator, this service, may ask. Never throws.</p>
     */
    public LockedGift recordLockedGift(String paymentRequestId, String voucherId) {
        return switch (postReceipt(paymentRequestId, voucherId, "locked-gift", "locked gift", false)) {
            case RECORDED -> LockedGift.RECORDED;
            case REFUSED -> LockedGift.REFUSED;
            case UNAVAILABLE -> LockedGift.UNAVAILABLE;
        };
    }

    /** What core said to a holder-set receipt (#358 card purchases into the wallet's holder set). */
    public enum HolderSet {
        /** 201/200: core read gateway-customer's holder set for the coupon and recorded it. Ask the verdict again. */
        RECORDED,
        /** 422/409: core read it and refused: not this request's buyer, stall or amount, or another request's. */
        REFUSED,
        /** Anything else, a core without the endpoint included: nothing learned, retry later. */
        UNAVAILABLE
    }

    /**
     * Ask core to record that a coupon minted into the buyer's HOLDER SET answers this request
     * (imani-gateway-core, holder-set). A holder-set purchase has no DM, so no send can ever answer
     * it. Not a claim core believes: it names only the coupon, and core reads gateway-customer's own
     * holder-set record for it before recording anything. Only the request's creator, this
     * service, may ask. Never throws.
     */
    public HolderSet recordHolderSet(String paymentRequestId, String voucherId) {
        return switch (postReceipt(paymentRequestId, voucherId, "holder-set", "holder set", true)) {
            case RECORDED -> HolderSet.RECORDED;
            case REFUSED -> HolderSet.REFUSED;
            case UNAVAILABLE -> HolderSet.UNAVAILABLE;
        };
    }

    /** Whether a response body is core's JSON verdict ({"outcome": ...}) rather than a framework 404. */
    private static boolean hasOutcome(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        try {
            JsonNode node = MAPPER.readTree(body);
            return node != null && node.hasNonNull("outcome");
        } catch (Exception e) {
            return false;
        }
    }

    /** POST {voucherId} to /fulfilment/{request}/{path}: 200/201 recorded, 409/422 refused, else unavailable. */
    private LockedGift postReceipt(String paymentRequestId, String voucherId, String path, String what,
                                   boolean notFoundWithOutcomeRefuses) {
        if (!isEnabled() || paymentRequestId == null || paymentRequestId.length() < MINIMUM_ID_LENGTH
                || voucherId == null || voucherId.isBlank()) {
            return LockedGift.UNAVAILABLE;
        }
        String url = baseUrl + "/api/v1/atomic/fulfilment/" + paymentRequestId + "/" + path;
        try {
            byte[] body = MAPPER.writeValueAsBytes(MAPPER.createObjectNode().put("voucherId", voucherId));
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(url))
                            .timeout(timeout)
                            .header("Content-Type", "application/json")
                            .header("Authorization", authorization("POST", url, body))
                            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            return switch (response.statusCode()) {
                case 200, 201 -> LockedGift.RECORDED;
                // Holder-set only: core answers 404 with an outcome when it read the request
                // (UNREGISTERED, VOUCHER_NOT_FOUND): a refusal. A bare 404 is a core without the
                // endpoint. Locked-gift keeps every 404 unavailable, exactly as before.
                case 404 -> {
                    if (notFoundWithOutcomeRefuses && hasOutcome(response.body())) {
                        log.warn("Gateway refused the {} for {} (HTTP 404, {})", what, truncate(paymentRequestId),
                                truncate(response.body()));
                        yield LockedGift.REFUSED;
                    }
                    log.warn("{} receipt for {}: endpoint not found", what, truncate(paymentRequestId));
                    yield LockedGift.UNAVAILABLE;
                }
                case 409, 422 -> {
                    log.warn("Gateway refused the {} for {} (HTTP {})", what, truncate(paymentRequestId),
                            response.statusCode());
                    yield LockedGift.REFUSED;
                }
                default -> {
                    log.warn("{} receipt for {} returned status {}", what, truncate(paymentRequestId),
                            response.statusCode());
                    yield LockedGift.UNAVAILABLE;
                }
            };
        } catch (Exception e) {
            log.warn("Could not reach the gateway to record the {} for {}: {}",
                    what, truncate(paymentRequestId), e.getMessage());
            return LockedGift.UNAVAILABLE;
        }
    }

    /**
     * The coupons core counted towards the request, or null from a core that does not
     * say (before imani-wallet#287 U1). Null and empty differ: empty is "none counted".
     */
    private static List<String> voucherIds(JsonNode body) {
        JsonNode ids = body.get("voucherIds");
        if (ids == null || !ids.isArray()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        ids.forEach(id -> out.add(id.asText()));
        return List.copyOf(out);
    }

    private static String text(JsonNode body, String field) {
        return body.hasNonNull(field) ? body.get(field).asText() : null;
    }

    /**
     * A NIP-98 header for one GET.
     *
     * <p>No payload tag: the spec only requires one for requests with a body,
     * and a GET has none.
     */
    private String authorization(String method, String url) throws Exception {
        return authorization(method, url, null);
    }

    /**
     * A NIP-98 header signed by this service's key, for another route on another gateway
     * ({@link NostrCardPaymentNotifier} posts its gift wraps with it, imani-wallet#816).
     */
    public String signedAuthorization(String method, String url, byte[] payload) throws Exception {
        if (identity == null) {
            throw new IllegalStateException("no signing key configured");
        }
        return authorization(method, url, payload);
    }

    /** With a body, NIP-98 adds a {@code payload} tag: the SHA-256 of the exact bytes sent. */
    private String authorization(String method, String url, byte[] payload) throws Exception {
        long now = System.currentTimeMillis() / 1000L;
        String pubkey = identity.getPublicKey().toString();

        /*
         * Serialised by Jackson, NOT by string concatenation.
         *
         * The first version built this JSON by hand. A payment request id or a
         * base URL containing a quote or a backslash would have escaped the
         * string it was in, and the consequences run from a malformed event the
         * gateway rejects to a forged extra tag inside a signed event. Neither
         * is acceptable when the whole point of the event is to be trusted.
         *
         * NIP-01's id is a hash over an array with EXACTLY this shape and
         * order: [0, pubkey, created_at, kind, tags, content]. Jackson escapes
         * the values and preserves the order, which is all the canonical form
         * requires here.
         */
        com.fasterxml.jackson.databind.node.ArrayNode tags = MAPPER.createArrayNode();
        tags.add(MAPPER.createArrayNode().add("u").add(url));
        tags.add(MAPPER.createArrayNode().add("method").add(method));
        /*
         * created_at is whole seconds, so without this two calls for the same method and URL
         * in the same second (discharge does check, POST, check) hash to the same id, and
         * core's replay store, keyed on the id, rejects the second with 401 "Event ID already
         * used". Nip98AuthFilter ignores tags it does not know.
         */
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        tags.add(MAPPER.createArrayNode().add("nonce").add(HexFormat.of().formatHex(nonce)));
        if (payload != null) {
            tags.add(MAPPER.createArrayNode().add("payload")
                    .add(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload))));
        }

        com.fasterxml.jackson.databind.node.ArrayNode canonical = MAPPER.createArrayNode();
        canonical.add(0);
        canonical.add(pubkey);
        canonical.add(now);
        canonical.add(KIND_HTTP_AUTH);
        canonical.add(tags);
        canonical.add("");

        byte[] id = MessageDigest.getInstance("SHA-256")
                .digest(MAPPER.writeValueAsBytes(canonical));

        com.fasterxml.jackson.databind.node.ObjectNode event = MAPPER.createObjectNode();
        event.put("id", HexFormat.of().formatHex(id));
        event.put("pubkey", pubkey);
        event.put("created_at", now);
        event.put("kind", KIND_HTTP_AUTH);
        event.set("tags", tags);
        event.put("content", "");
        /*
         * BIP-340 over the raw 32-byte id, as NIP-01 and the gateways' Nip98AuthFilter
         * require. NOT identity.sign(...): nostr-java's Identity.sign hashes its input
         * again and signs sha256(id), which every gateway rejects as "Invalid signature" (B2).
         */
        byte[] auxRand = new byte[32];
        RANDOM.nextBytes(auxRand);
        event.put("sig", HexFormat.of().formatHex(
                Schnorr.sign(id, identity.getPrivateKey().getRawData(), auxRand)));

        return "Nostr " + Base64.getEncoder()
                .encodeToString(MAPPER.writeValueAsBytes(event));
    }

    /**
     * This service's own public key, hex.
     *
     * <p>Exposed so a deployment can enrol it: the gateway must recognise the
     * key before any fulfilment check will be authorised, and discovering that
     * at the first discharge is worse than reading it from a health endpoint.
     */
    public String publicKeyHex() {
        return identity == null ? null : identity.getPublicKey().toString();
    }

    private static String truncate(String value) {
        return value == null || value.length() <= 12 ? value : value.substring(0, 12) + "...";
    }
}
