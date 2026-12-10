package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * NIP-98 events must never repeat an id. created_at is whole seconds, and core's replay store
 * (imani-security Nip98ReplayStore.tryAcquire) is keyed on the event id, so two same-method,
 * same-URL calls in one second were the same event and the second got 401 "Event ID already
 * used". Discharge does check, POST locked-gift, check: the second check was refused and a
 * locked gift never discharged.
 *
 * <p>The fake core below behaves like that replay store: a seen id is a 401.
 */
class Nip98ReplayTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SERVICE_KEY = "3".repeat(64);
    private static final String EVENT = "evt_nip98_replay";
    private static final String REQUEST = "23d7964798e2ea66680ead08a13be4db";
    private static final String STALL = "1c4be7be8c27506e0ce4b7df7c051c7a7f50e650bdf8d9305a63324febafead1";
    private static final String R = "2c0588136557aab5afcceb9299a02b5157e4a84fa633cc5fb4740c82d0ecdabf";
    private static final String VOUCHER = "7c2e2186-bb11-4f0f-ac07-b29fab6086fc";

    private HttpServer server;
    private final Set<String> seenIds = ConcurrentHashMap.newKeySet();
    /** Every request: method, created_at, event id, status answered. */
    private final List<Seen> requests = new CopyOnWriteArrayList<>();
    private volatile boolean locked;

    record Seen(String method, long createdAt, String id, int status) {}

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/atomic/fulfilment/", this::core);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void core(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        JsonNode event = MAPPER.readTree(Base64.getDecoder().decode(header.substring("Nostr ".length())));
        String id = event.get("id").asText();
        String method = exchange.getRequestMethod();
        if (!seenIds.add(id)) {
            requests.add(new Seen(method, event.get("created_at").asLong(), id, 401));
            reply(exchange, 401, Map.of("error", "Event ID already used"));
            return;
        }
        requests.add(new Seen(method, event.get("created_at").asLong(), id, 200));
        if ("POST".equals(method) && exchange.getRequestURI().getPath().endsWith("/locked-gift")) {
            locked = true;
            reply(exchange, 201, Map.of("outcome", "RECORDED"));
            return;
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("fulfilled", locked);
        answer.put("issuerId", STALL);
        answer.put("amount", locked ? 1000 : 0);
        answer.put("unit", "GBP");
        answer.put("creatorPubkey", event.get("pubkey").asText());
        if (locked) {
            answer.put("recipientPubkey", R);
            answer.put("voucherIds", List.of(VOUCHER));
        } else {
            answer.put("reason", "unpaid");
        }
        reply(exchange, 200, answer);
    }

    private static void reply(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] out = MAPPER.writeValueAsBytes(body);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    private GatewayFulfilmentClient client() {
        return new GatewayFulfilmentClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), SERVICE_KEY, Duration.ofSeconds(5));
    }

    private void reset() {
        seenIds.clear();
        requests.clear();
        locked = false;
    }

    private List<Seen> gets() {
        return requests.stream().filter(s -> s.method().equals("GET")).toList();
    }

    // RED on master: the two GETs carry the same id, and the second is a 401 (UNKNOWN).
    @Test
    void twoChecksInTheSameSecondHaveDistinctIdsAndBothPassTheReplayStore() {
        GatewayFulfilmentClient client = client();
        // Retried only if the pair straddles a second boundary, so the case under test is certain.
        for (int attempt = 0; attempt < 10; attempt++) {
            reset();
            GatewayFulfilmentClient.Answer first = client.check(REQUEST);
            GatewayFulfilmentClient.Answer second = client.check(REQUEST);
            List<Seen> gets = gets();
            if (gets.get(0).createdAt() != gets.get(1).createdAt()) {
                continue;
            }
            assertNotEquals(gets.get(0).id(), gets.get(1).id(), "same method+URL+second must not repeat an id");
            assertEquals(Fulfilment.NOT_FULFILLED, first.fulfilment());
            assertEquals(Fulfilment.NOT_FULFILLED, second.fulfilment(), "second check was refused as a replay");
            assertTrue(requests.stream().allMatch(s -> s.status() == 200));
            return;
        }
        throw new AssertionError("could not land two checks in one second");
    }

    // RED on master: check, POST locked-gift, check. The second check replays the first id, is
    // refused, and the gift is left UNVERIFIABLE instead of DISCHARGED.
    @Test
    void aLockedGiftDischargesInOnePassAgainstAReplayCheckingCore() {
        for (int attempt = 0; attempt < 10; attempt++) {
            reset();
            StripePurchase gift = gift();
            StripePurchaseRepository purchases = mock(StripePurchaseRepository.class);
            when(purchases.findByEventId(EVENT)).thenReturn(Optional.of(gift));
            when(purchases.save(any())).thenAnswer(i -> i.getArgument(0));
            PurchaseDischargeService service = new PurchaseDischargeService(purchases, client());

            PurchaseDischargeService.Result result = service.discharge(EVENT, VOUCHER, STALL);

            List<Seen> gets = gets();
            if (gets.size() == 2 && gets.get(0).createdAt() != gets.get(1).createdAt()) {
                continue;
            }
            assertEquals(List.of("GET", "POST", "GET"), new ArrayList<>(requests.stream().map(Seen::method).toList()));
            assertTrue(requests.stream().allMatch(s -> s.status() == 200), "a request was refused as a replay: " + requests);
            assertEquals(PurchaseDischargeService.Result.DISCHARGED, result);
            assertEquals(StripePurchase.Status.DISCHARGED, gift.getStatus());
            return;
        }
        throw new AssertionError("could not land both checks in one second");
    }

    private static StripePurchase gift() {
        StripePurchase gift = new StripePurchase();
        gift.setEventId(EVENT);
        gift.setPaymentRequestId(REQUEST);
        gift.setStatus(StripePurchase.Status.ISSUED);
        gift.setDeliveryKind("email");
        gift.setRefundPubkey(R);
        gift.setStallPubkey(STALL);
        gift.setVoucherId(VOUCHER);
        gift.setAmountMinor(1000L);
        gift.setCurrency("gbp");
        gift.setCreatedAt(Instant.now().minusSeconds(3600));
        return gift;
    }
}
