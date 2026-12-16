package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import lombok.extern.slf4j.Slf4j;
import nostr.base.Kinds;
import nostr.base.PublicKey;
import nostr.encryption.GiftWrapper;
import nostr.encryption.Nip59GiftWrapper;
import nostr.event.BaseTag;
import nostr.event.impl.GenericEvent;
import nostr.event.impl.Rumor;
import nostr.event.json.EventJsonMapper;
import nostr.id.Identity;

/**
 * Delivers {@link CardPaymentNotice}s as NIP-17 DMs (imani-wallet#816).
 *
 * <h2>Which existing infrastructure, and why this one</h2>
 *
 * <p>The same route imani-wallet's subscription service uses to tell a stall its plan changed
 * ({@code services/subscription/statusNotifier.ts}): a kind-1059 gift wrap handed to
 * gateway-customer's event index ({@code POST /api/v1/nostr/events}, NIP-98), which is exactly
 * where every wallet's DM poll reads. The wallet already dispatches typed rumors from that poll
 * (terminal credentials, holder-ready notices, gift notices) into its notification bell, so a new
 * {@code type} is all the wallet needs.
 *
 * <p>Considered and not chosen: gateway-core's Web Push and its incoming-notification queue. Both
 * are shaped for "a coupon is on its way" (an amount received, a delivery event id) and would show a
 * refund as money arriving; reusing them would need a new event type in gateway-core and a new
 * service credential, for a notice that the DM poll already carries end to end.
 *
 * <p>Sealed by this service's own key ({@code purchase.gateway.private-key}), the key it already
 * holds to sign NIP-98 to the gateway. It holds no stall's authority, which is why the wallet
 * re-reads the purchase state instead of trusting the notice.
 *
 * <p>Sent off the webhook thread, retried a few times, never fatal.
 */
@Slf4j
public class NostrCardPaymentNotifier implements CardPaymentNotifier {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String EVENTS_PATH = "/api/v1/nostr/events";
    private static final List<Duration> RETRIES = List.of(Duration.ZERO, Duration.ofSeconds(2), Duration.ofSeconds(10));

    private final String eventsUrl;
    private final Identity identity;
    private final GiftWrapper wrapper;
    private final GatewayFulfilmentClient signer;
    private final HttpClient http;
    private final Duration timeout;
    private final ExecutorService executor;
    private final List<Duration> retries;

    /**
     * @param indexBaseUrl gateway-customer's base URL
     * @param privateKeyHex this service's key, the one {@code signer} signs NIP-98 with
     */
    public NostrCardPaymentNotifier(String indexBaseUrl, String privateKeyHex, GatewayFulfilmentClient signer,
                                    Duration timeout) {
        this(indexBaseUrl, privateKeyHex, signer, timeout, HttpClient.newBuilder().connectTimeout(timeout).build(),
                Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "card-payment-notifier");
                    t.setDaemon(true);
                    return t;
                }), RETRIES);
    }

    NostrCardPaymentNotifier(String indexBaseUrl, String privateKeyHex, GatewayFulfilmentClient signer,
                             Duration timeout, HttpClient http, ExecutorService executor, List<Duration> retries) {
        this.eventsUrl = indexBaseUrl.replaceAll("/+$", "") + EVENTS_PATH;
        this.identity = Identity.create(privateKeyHex);
        this.wrapper = new Nip59GiftWrapper(identity);
        this.signer = signer;
        this.timeout = timeout;
        this.http = http;
        this.executor = executor;
        this.retries = retries;
    }

    /** Notices on when both an index URL and a key are configured, otherwise {@link #NONE}. */
    public static CardPaymentNotifier configured(String indexBaseUrl, String privateKeyHex,
                                                 GatewayFulfilmentClient signer, Duration timeout) {
        if (indexBaseUrl == null || indexBaseUrl.isBlank() || privateKeyHex == null || privateKeyHex.isBlank()
                || signer == null) {
            log.warn("card_payment_notices_off: purchase.notify.index-url or purchase.gateway.private-key is not set;"
                    + " stalls and holders are not told about refunds and disputes");
            return NONE;
        }
        return new NostrCardPaymentNotifier(indexBaseUrl.trim(), privateKeyHex.trim(), signer, timeout);
    }

    @Override
    public void send(String recipientPubkey, CardPaymentNotice notice) {
        executor.execute(() -> deliver(recipientPubkey, notice));
    }

    void deliver(String recipientPubkey, CardPaymentNotice notice) {
        String body;
        try {
            body = indexBody(wrap(recipientPubkey, notice));
        } catch (RuntimeException e) {
            log.warn("card_payment_notice_wrap_failed kind={} audience={} reason={}",
                    notice.kind(), notice.audience(), e.getMessage());
            return;
        }
        for (int attempt = 0; attempt < retries.size(); attempt++) {
            try {
                Thread.sleep(retries.get(attempt).toMillis());
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(eventsUrl))
                        .timeout(timeout)
                        .header("Content-Type", "application/json")
                        .header("Authorization", signer.signedAuthorization("POST", eventsUrl, bytes))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                        .build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() / 100 == 2) {
                    log.info("card_payment_notice_sent kind={} audience={} notice={}",
                            notice.kind(), notice.audience(), notice.noticeId());
                    return;
                }
                log.warn("card_payment_notice_refused kind={} audience={} status={} attempt={}",
                        notice.kind(), notice.audience(), r.statusCode(), attempt + 1);
                if (r.statusCode() / 100 == 4 && r.statusCode() != 429) {
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("card_payment_notice_unsent kind={} audience={} attempt={} reason={}",
                        notice.kind(), notice.audience(), attempt + 1, e.getMessage());
            }
        }
    }

    /** A kind-14 rumor, sealed by this service and wrapped for one recipient. */
    GenericEvent wrap(String recipientPubkey, CardPaymentNotice notice) {
        PublicKey recipient = new PublicKey(recipientPubkey);
        Rumor rumor = Rumor.create(identity.getPublicKey(), Kinds.CHAT_MESSAGE,
                List.of(BaseTag.create("p", recipientPubkey)), notice.toJson());
        return wrapper.wrap(rumor, recipient);
    }

    /** gateway-customer's NostrEventDto reads {@code createdAt}, not NIP-01's {@code created_at}. */
    static String indexBody(GenericEvent event) {
        try {
            ObjectNode n = (ObjectNode) JSON.readTree(EventJsonMapper.getMapper().writeValueAsString(event));
            if (n.has("created_at")) {
                n.set("createdAt", n.remove("created_at"));
            }
            return JSON.writeValueAsString(n);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** This service's notifying key, hex, for logs and enrolment. */
    public String publicKeyHex() {
        return identity.getPublicKey().toString();
    }
}
