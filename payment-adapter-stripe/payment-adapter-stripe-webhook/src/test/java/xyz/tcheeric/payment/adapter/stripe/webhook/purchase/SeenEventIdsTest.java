package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** payment-adapter#366: the holder read's bounded, in-memory NIP-98 replay cache. */
class SeenEventIdsTest {

    static final String A = "a".repeat(64);
    static final String B = "b".repeat(64);

    /** A clock the test moves forward. */
    static final class Moving extends Clock {
        Instant now = Instant.parse("2026-12-15T12:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void theSameIdTwiceIsRefusedTheSecondTime() {
        SeenEventIds seen = new SeenEventIds(new Moving());
        assertTrue(seen.firstUse(A));
        assertFalse(seen.firstUse(A));
        assertFalse(seen.firstUse(A.toUpperCase()), "hex case does not make a new id");
        assertTrue(seen.firstUse(B));
    }

    @Test
    void anIdIsEvictedAfterTheTtl() {
        Moving clock = new Moving();
        SeenEventIds seen = new SeenEventIds(clock);
        assertTrue(seen.firstUse(A));

        clock.now = clock.now.plus(SeenEventIds.DEFAULT_TTL).minusSeconds(1);
        assertFalse(seen.firstUse(A), "still remembered inside the TTL");

        clock.now = clock.now.plusSeconds(1);
        assertEquals(0, seen.size(), "evicted at the TTL");
        assertTrue(seen.firstUse(A));
    }

    @Test
    void theTtlOutlastsTheSixtySecondSignatureWindow() {
        assertTrue(SeenEventIds.DEFAULT_TTL.compareTo(Duration.ofSeconds(60)) > 0);
    }

    @Test
    void theSizeCapDropsTheOldestFirst() {
        SeenEventIds seen = new SeenEventIds(new Moving(), Duration.ofSeconds(120), 2);
        String c = "c".repeat(64);
        assertTrue(seen.firstUse(A));
        assertTrue(seen.firstUse(B));
        assertTrue(seen.firstUse(c));
        assertEquals(2, seen.size());
        assertFalse(seen.firstUse(c));
        assertFalse(seen.firstUse(B));
        assertTrue(seen.firstUse(A), "the oldest was dropped at the cap");
    }
}
