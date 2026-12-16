package xyz.tcheeric.payment.adapter.stripe.webhook.gifting;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Function;

/**
 * imani-deploy#639: asks imani-checkout-shopify {@code GET /internal/v1/shop-keys/{S}} whether Imani's
 * Shopify app holds the shop key S. This is evidence the stall cannot fake: a stall that labels a
 * Shopify shop "woocommerce" still has its S in that registry.
 *
 * <p>Answers {@code Optional.of(true|false)} only for a well-formed 200. Anything else (unset, 4xx,
 * 5xx, timeout, an odd body) is empty, which {@link GiftingService#codeGiftable} treats as a refusal.
 */
public final class ShopifyKeyLookup implements Function<String, Optional<Boolean>> {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String baseUrl;
    private final String token;
    private final Duration timeout;
    private final HttpClient http;

    /**
     * The explicit {@code shopify-keys-url} for an environment that runs no imani-checkout-shopify
     * registry, so Imani holds no Shopify shop key there. Never a default: imani-deploy's
     * check-gifting-flags.sh refuses it when the compose file runs the connector.
     */
    public static final String NO_REGISTRY = "none";

    public ShopifyKeyLookup(String baseUrl, String token, Duration timeout) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        this.token = token == null ? "" : token.trim();
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public Optional<Boolean> apply(String shopKey) {
        String s = shopKey == null ? "" : shopKey.toLowerCase(java.util.Locale.ROOT);
        if (NO_REGISTRY.equals(baseUrl)) {
            return s.matches("^[0-9a-f]{64}$") ? Optional.of(false) : Optional.empty();
        }
        if (baseUrl.isEmpty() || token.isEmpty() || !s.matches("^[0-9a-f]{64}$")) {
            return Optional.empty();
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/internal/v1/shop-keys/" + s))
                    .timeout(timeout).header("Authorization", "Bearer " + token).GET().build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            return res.statusCode() == 200 ? parse(res.body()) : Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** Pure: {@code {"held": true|false}}, or empty. */
    static Optional<Boolean> parse(String body) {
        try {
            JsonNode held = MAPPER.readTree(body == null ? "" : body).path("held");
            return held.isBoolean() ? Optional.of(held.booleanValue()) : Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
