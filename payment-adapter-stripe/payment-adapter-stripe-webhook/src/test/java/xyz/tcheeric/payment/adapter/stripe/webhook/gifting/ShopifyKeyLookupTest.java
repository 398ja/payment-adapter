package xyz.tcheeric.payment.adapter.stripe.webhook.gifting;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShopifyKeyLookupTest {
    @Test
    void onlyAWellFormedAnswerCounts() {
        assertEquals(Optional.of(true), ShopifyKeyLookup.parse("{\"held\":true}"));
        assertEquals(Optional.of(false), ShopifyKeyLookup.parse("{\"held\":false}"));
        for (String bad : new String[] {"", "{}", "{\"held\":\"false\"}", "{\"held\":0}", "not json", null}) {
            assertEquals(Optional.empty(), ShopifyKeyLookup.parse(bad), String.valueOf(bad));
        }
    }

    @Test
    void unsetOrUnreachableIsEmptyNeverFalse() {
        String s = "5".repeat(64);
        assertEquals(Optional.empty(), new ShopifyKeyLookup("", "tok", Duration.ofMillis(300)).apply(s));
        assertEquals(Optional.empty(), new ShopifyKeyLookup("http://127.0.0.1:1", "", Duration.ofMillis(300)).apply(s));
        assertEquals(Optional.empty(), new ShopifyKeyLookup("http://127.0.0.1:1", "tok", Duration.ofMillis(300)).apply(s));
        assertEquals(Optional.empty(), new ShopifyKeyLookup("http://127.0.0.1:1", "tok", Duration.ofMillis(300)).apply("not-hex"));
    }

    @Test
    void anEnvironmentWithNoShopifyRegistrySaysSoExplicitly() {
        assertEquals(Optional.of(false), new ShopifyKeyLookup("none", "", Duration.ofMillis(300)).apply("5".repeat(64)));
        assertEquals(Optional.empty(), new ShopifyKeyLookup("none", "", Duration.ofMillis(300)).apply("not-hex"));
        assertEquals(Optional.empty(), new ShopifyKeyLookup("None", "", Duration.ofMillis(300)).apply("5".repeat(64)));
    }

    @Test
    void aMyshopifyHostIsShopifyWhateverTheRecordSays() {
        assertTrue(BuyerRoleReader.OnlineShop.onShopifyHost("https://olive.myshopify.com"));
        assertTrue(BuyerRoleReader.OnlineShop.onShopifyHost("https://OLIVE.MyShopify.com/shop"));
        assertFalse(BuyerRoleReader.OnlineShop.onShopifyHost("https://olive.example"));
        assertFalse(BuyerRoleReader.OnlineShop.onShopifyHost("https://notmyshopify.com"));
    }
}
