package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * recordHolderSet over real HTTP against gateway-core's holder-set contract:
 * 201/200 recorded; 409, 422, and 404 WITH an outcome body refused (terminal); a bare 404 (core
 * without the endpoint), 503 and anything else unavailable (retry).
 */
class GatewayFulfilmentHolderSetTest {

    private static final String REQUEST = "a6c9422eb46dfcc3fe9d04950584eb7a";
    private static final String VOUCHER = "0b01061c-aa17-4f3a-8536-9abf828864bb";

    private HttpServer server;
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private volatile int status;
    private volatile String reply;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/atomic/fulfilment/", exchange -> {
            path.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = reply == null ? new byte[0] : reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                exchange.getResponseBody().write(out);
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private GatewayFulfilmentClient client() {
        return new GatewayFulfilmentClient("http://127.0.0.1:" + server.getAddress().getPort(),
                "3".repeat(64), Duration.ofSeconds(5));
    }

    @Test
    void created() {
        mapsCoresAnswer(201, "{\"outcome\":\"RECORDED\"}", GatewayFulfilmentClient.HolderSet.RECORDED);
    }

    @Test
    void alreadyRecorded() {
        mapsCoresAnswer(200, null, GatewayFulfilmentClient.HolderSet.RECORDED);
    }

    @Test
    void refused() {
        mapsCoresAnswer(422, "{\"outcome\":\"REFUSED\",\"reason\":\"holder_key_mismatch\"}", GatewayFulfilmentClient.HolderSet.REFUSED);
    }

    @Test
    void issuedElsewhere() {
        mapsCoresAnswer(409, "{\"outcome\":\"VOUCHER_ISSUED_ELSEWHERE\"}", GatewayFulfilmentClient.HolderSet.REFUSED);
    }

    @Test
    void unregisteredWithOutcome() {
        mapsCoresAnswer(404, "{\"outcome\":\"UNREGISTERED\"}", GatewayFulfilmentClient.HolderSet.REFUSED);
    }

    @Test
    void bareNotFoundIsACoreWithoutTheEndpoint() {
        mapsCoresAnswer(404, null, GatewayFulfilmentClient.HolderSet.UNAVAILABLE);
    }

    @Test
    void unavailable() {
        mapsCoresAnswer(503, "{\"outcome\":\"UNAVAILABLE\"}", GatewayFulfilmentClient.HolderSet.UNAVAILABLE);
    }

    @Test
    void forbiddenIsNotAnAccusation() {
        mapsCoresAnswer(403, null, GatewayFulfilmentClient.HolderSet.UNAVAILABLE);
    }

    // The buyer's wallet has not written the holder set yet (offline after paying): core answers
    // 503 no_holder_set, a retry, never a refusal (review of core #255).
    @Test
    void noHolderSetYetIsRetriedNotRefused() {
        mapsCoresAnswer(503, "{\"outcome\":\"UNAVAILABLE\",\"reason\":\"no_holder_set\"}",
                GatewayFulfilmentClient.HolderSet.UNAVAILABLE);
    }

    // The 404 refusal is holder-set only: a locked gift's 404, outcome body or not, stays unavailable.
    @Test
    void aLockedGift404WithAnOutcomeStaysUnavailable() {
        status = 404;
        reply = "{\"outcome\":\"UNREGISTERED\"}";
        assertEquals(GatewayFulfilmentClient.LockedGift.UNAVAILABLE, client().recordLockedGift(REQUEST, VOUCHER));
        assertEquals("POST /api/v1/atomic/fulfilment/" + REQUEST + "/locked-gift", path.get());
    }

    private void mapsCoresAnswer(int code, String json, GatewayFulfilmentClient.HolderSet expected) {
        status = code;
        reply = json;

        assertEquals(expected, client().recordHolderSet(REQUEST, VOUCHER));
        assertEquals("POST /api/v1/atomic/fulfilment/" + REQUEST + "/holder-set", path.get());
        assertTrue(body.get().contains("\"voucherId\":\"" + VOUCHER + "\""), body.get());
    }
}
