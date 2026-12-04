package xyz.tcheeric.payment.adapter.core.client;

import java.net.http.HttpClient;
import lombok.Getter;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import xyz.tcheeric.payment.adapter.core.common.QuoteRef;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import xyz.tcheeric.payment.adapter.core.model.entity.GatewayEntity;
import xyz.tcheeric.payment.adapter.core.model.entity.GatewayPayment;
import xyz.tcheeric.payment.adapter.core.model.entity.GatewayQuote;

/**
 * Base REST client providing common CRUD operations for gateway entities.
 *
 * @param <T> type of gateway entity handled by the client
 */
@Slf4j
public abstract class AbstractBaseClient<T extends GatewayEntity> {

    /**
     * PATCH-capable on purpose.
     *
     * <p>The default {@code new RestTemplate()} uses {@code SimpleClientHttpRequestFactory},
     * built on {@code HttpURLConnection}, which rejects PATCH before anything reaches the
     * network:
     *
     * <pre>java.net.ProtocolException: Invalid HTTP method: PATCH</pre>
     *
     * <p>That mattered for #245, where a full-object PUT used to stamp one bookkeeping field
     * silently reverted a quote's {@code state} from PAID to PENDING and cost three real sales.
     * The fix is a targeted partial update, and a targeted partial update needs PATCH to work.
     *
     * <p>{@code JdkClientHttpRequestFactory} is Spring's wrapper over {@code java.net.http},
     * which supports arbitrary methods. Chosen over Apache HttpClient because it needs no new
     * dependency — verified that this module's classpath carries no httpclient at all, so the
     * usual advice to "just add HttpComponents" would have meant a new artifact in every
     * consumer.
     *
     * <p><strong>Timeouts are set explicitly.</strong> Neither factory bounds a read by default
     * — the old one carried {@code readTimeout=-1}, this one {@code readTimeout=null}, both
     * meaning "wait forever". That was pre-existing rather than introduced here, but these
     * clients are called from a webhook thread while a payment is in flight, and a gateway that
     * accepts a connection and never answers would hang that thread indefinitely. Thirty
     * seconds is far longer than any healthy call on this path and still bounded.
     */
    @Getter
    protected final RestTemplate restTemplate = new RestTemplate(SHARED_FACTORY);
    private final String entity;
    private final Class<T> entityClass;
    private final String baseUrl;

    /**
     * One transport for every client in the process.
     *
     * <p>Call sites build a client per request ({@code new QuoteClient()} in PhoenixdGateway and
     * the webhook handlers), and a {@link JdkClientHttpRequestFactory} built without an
     * {@link HttpClient} creates its own: a selector thread and an empty connection pool each
     * time, so no connection was ever reused. On a 300-customer staging market day that made
     * quote lookups from the mint take hundreds of milliseconds instead of ~10. The JDK client
     * is thread-safe and meant to be shared.
     */
    private static final JdkClientHttpRequestFactory SHARED_FACTORY = timeoutBoundedFactory();

    private static JdkClientHttpRequestFactory timeoutBoundedFactory() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(30));
        return factory;
    }

    protected AbstractBaseClient(@NonNull String entity, @NonNull Class<T> entityClass) {
        this(null, entity, entityClass);
    }

    protected AbstractBaseClient(String explicitBaseUrl, @NonNull String entity, @NonNull Class<T> entityClass) {
        this.entity = entity;
        this.entityClass = entityClass;
        this.baseUrl = GatewayClientConfig.resolveBaseUrl(explicitBaseUrl);
        log.debug("Resolved gateway API base URL: {}", this.baseUrl);
    }

    public T get(@NonNull Long id) {
        String url = getUrl() + "/" + id;
        log.info("[{}] GET byId start: id={}, url={}", entity, id, url);
        ResponseEntity<T> response = restTemplate.getForEntity(url, entityClass);
        log.info("[{}] GET byId success: {}", entity, describe(response.getBody()));
        return response.getBody();
    }

    public T getByEntityId(@NonNull String entityId) {
        String url;
        if (entityClass.equals(GatewayPayment.class)) {
            url = getUrl() + "/search/findByPaymentId?paymentId=" + entityId;
        } else if (entityClass.equals(GatewayQuote.class)) {
            url = getUrl() + "/search/findByQuoteId?quoteId=" + entityId;
        } else {
            throw new IllegalArgumentException("Unsupported entity type: " + entityClass.getName());
        }
        // The entity id is a quote id (or a payment id keyed to one), which is a bearer claim on the
        // payment (cashu-mint#531), so neither it, the URL carrying it, nor the body is logged.
        log.info("[{}] GET byEntityId start: entity_ref={}", entity, QuoteRef.of(entityId));
        ResponseEntity<T> response = restTemplate.getForEntity(url, entityClass);
        log.info("[{}] GET byEntityId success: {}", entity, describe(response.getBody()));
        return response.getBody();
    }

    public T create(@NonNull T entity) {
        String url = getUrl();
        // `entity` here is the parameter, not the resource name: its toString carries the quote id.
        log.info("[{}] POST create start: {}", this.entity, describe(entity));
        HttpEntity<T> request = new HttpEntity<>(entity);
        ResponseEntity<T> response = restTemplate.exchange(url, HttpMethod.POST, request, entityClass);
        log.info("[{}] POST create success: {}", this.entity, describe(response.getBody()));
        return response.getBody();
    }

    public void delete(@NonNull Long id) {
        String url = getUrl() + "/" + id;
        log.info("[{}] DELETE start: id={}, url={}", entity, id, url);
        restTemplate.delete(url);
        log.info("[{}] DELETE success: id={}", entity, id);
    }

    /**
     * A log line for an entity that leaves out its quote id, which the entity's own
     * {@code toString} would print: the database id, the quote's ref and the state.
     */
    protected static String describe(GatewayEntity body) {
        if (body instanceof GatewayQuote quote) {
            return "id=" + quote.getId() + " quote_ref=" + QuoteRef.of(quote.getQuoteId()) + " state=" + quote.getState();
        }
        if (body instanceof GatewayPayment payment) {
            return "id=" + payment.getId() + " quote_ref=" + QuoteRef.of(payment.getQuoteId()) + " state=" + payment.getState();
        }
        return body == null ? "(empty)" : body.getClass().getSimpleName();
    }

    protected String getUrl() {
        return baseUrl + "/" + entity;
    }

    /**
     * The adapter this client talks to, as resolved from {@code GATEWAY_API_BASE_URL} and friends.
     * Also where the adapter's own endpoints (its {@code /webhook/*} servlet) are reachable from
     * this process, including inside cashu-mint, where the gateway is built by reflection and no
     * Spring property reaches it.
     */
    public String getBaseUrl() {
        return baseUrl;
    }
}
