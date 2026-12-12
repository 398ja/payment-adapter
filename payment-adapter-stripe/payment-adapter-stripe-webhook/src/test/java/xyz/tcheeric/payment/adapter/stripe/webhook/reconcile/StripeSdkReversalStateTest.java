package xyz.tcheeric.payment.adapter.stripe.webhook.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;
import xyz.tcheeric.payment.adapter.stripe.webhook.reconcile.ReversalStateReader.ReversalState;

/**
 * {@link StripeSdkReconcileSource#reversalState} (payment-adapter#362) against stripe-mock shaped
 * fixtures served from loopback: the PaymentIntent's latest charge, then its latest dispute only when
 * the charge says it is disputed.
 */
class StripeSdkReversalStateTest {

    private static final String ACCOUNT = "acct_stall1";

    private HttpServer server;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private String intentFixture = "payment-intent-disputed.json";
    private int disputeStatus = 200;
    private StripeSdkReconcileSource source;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/payment_intents/", exchange -> serve(exchange, 200, intentFixture));
        server.createContext("/v1/disputes", exchange -> serve(exchange, disputeStatus, "disputes-needs-response.json"));
        server.start();
        StripeGatewayProperties properties = new StripeGatewayProperties();
        properties.setSecretKey("sk_test_reversal");
        properties.setApiBase("http://127.0.0.1:" + server.getAddress().getPort());
        source = new StripeSdkReconcileSource(properties);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void serve(HttpExchange exchange, int status, String fixture) throws IOException {
        requests.add(exchange.getRequestURI().toString());
        byte[] body;
        if (status == 200) {
            try (InputStream in = getClass().getResourceAsStream("/stripe-mock/" + fixture)) {
                body = in.readAllBytes();
            }
        } else {
            body = "{\"error\":{\"type\":\"api_error\",\"message\":\"down\"}}".getBytes(StandardCharsets.UTF_8);
        }
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    /** A disputed charge is followed by a read of its latest dispute, with Stripe's raw status and amount. */
    @Test
    void readsTheLatestDisputeOfADisputedCharge() {
        ReversalState state = source.reversalState(ACCOUNT, "pi_lost");

        assertThat(requests.get(1)).startsWith("/v1/disputes").contains("payment_intent=pi_lost").contains("limit=1");
        assertThat(state.dispute()).isPresent();
        assertThat(state.dispute().get().id()).isEqualTo("dp_reconcile");
        assertThat(state.dispute().get().status()).isEqualTo("needs_response");
        assertThat(state.dispute().get().amountMinor()).isEqualTo(300L);
        assertThat(state.refundedMinor()).isZero();
    }

    /** An undisputed charge costs one call and carries no dispute. */
    @Test
    void anUndisputedChargeIsNotAskedForDisputes() {
        intentFixture = "payment-intent-refunded.json";

        ReversalState state = source.reversalState(ACCOUNT, "pi_lost");

        assertThat(requests).hasSize(1);
        assertThat(state.dispute()).isEmpty();
        assertThat(state.refundedMinor()).isEqualTo(500L);
    }

    /** A failed dispute read is a reconcile failure, never an empty answer that would look intact. */
    @Test
    void aFailedDisputeReadThrows() {
        disputeStatus = 500;

        assertThatThrownBy(() -> source.reversalState(ACCOUNT, "pi_lost"))
                .isInstanceOf(StripeReconcileException.class);
    }
}
