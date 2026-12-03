package xyz.tcheeric.payment.adapter.core.client;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every call site builds a fresh client ({@code new QuoteClient()} per request in
 * PhoenixdGateway and the webhook handlers). When each client built its own
 * {@code java.net.http.HttpClient}, every request started a selector thread and opened a new
 * connection, with nothing kept alive. Under a 300-customer staging market day this showed up
 * as {@code Thread.start0} in the mint's thread dumps and quote lookups slowing from ~10 ms to
 * several hundred.
 */
class SharedHttpTransportTest {

    @Test
    @DisplayName("clients share one HTTP transport rather than one per instance")
    void clientsShareOneTransport() {
        QuoteClient first = new QuoteClient();
        QuoteClient second = new QuoteClient();
        PaymentClient third = new PaymentClient();

        assertThat(first.getRestTemplate().getRequestFactory())
                .isSameAs(second.getRestTemplate().getRequestFactory())
                .isSameAs(third.getRestTemplate().getRequestFactory());
    }
}
