package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * NIP-98 event ids already answered on the holder read (payment-adapter#366), so an exact replay is
 * refused the way the other NIP-98 routes refuse it. In memory and bounded: the route is a read-only
 * GET, so forgetting the ids on a restart costs nothing that the 60 s signature window does not
 * already close.
 *
 * <p>An id is kept for {@link #DEFAULT_TTL} (a margin over the verifier's 60 s window), then evicted.
 * At {@link #DEFAULT_MAX_ENTRIES} the oldest id is dropped first; that id is near or past its window.
 */
final class SeenEventIds {

    static final Duration DEFAULT_TTL = Duration.ofSeconds(120);
    static final int DEFAULT_MAX_ENTRIES = 100_000;

    private final Clock clock;
    private final long ttlMillis;
    private final int maxEntries;
    /** Insertion order is time order, so expiry walks from the head. */
    private final LinkedHashMap<String, Long> seen = new LinkedHashMap<>();

    SeenEventIds(Clock clock) {
        this(clock, DEFAULT_TTL, DEFAULT_MAX_ENTRIES);
    }

    SeenEventIds(Clock clock, Duration ttl, int maxEntries) {
        if (maxEntries < 1) {
            throw new IllegalArgumentException("maxEntries must be at least 1");
        }
        this.clock = clock;
        this.ttlMillis = ttl.toMillis();
        this.maxEntries = maxEntries;
    }

    /** True the first time an id is offered inside the TTL, false for a replay. */
    synchronized boolean firstUse(String eventId) {
        long now = clock.millis();
        evictExpired(now);
        String key = eventId.toLowerCase(java.util.Locale.ROOT);
        if (seen.containsKey(key)) {
            return false;
        }
        if (seen.size() >= maxEntries) {
            Iterator<String> oldest = seen.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
        seen.put(key, now + ttlMillis);
        return true;
    }

    synchronized int size() {
        evictExpired(clock.millis());
        return seen.size();
    }

    private void evictExpired(long now) {
        Iterator<Map.Entry<String, Long>> it = seen.entrySet().iterator();
        while (it.hasNext() && it.next().getValue() <= now) {
            it.remove();
        }
    }
}
