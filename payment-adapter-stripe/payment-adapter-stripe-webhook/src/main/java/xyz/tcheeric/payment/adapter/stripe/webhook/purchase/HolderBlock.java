package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Locale;
import java.util.Map;

/**
 * Custody Phase 3 item 13: the buyer's wallet as holder. Its NUT-20 quote key and its lock key,
 * public keys only, never anything that can spend.
 *
 * <p>The wallet sends it with a card purchase; it rides on the checkout's metadata, is recorded on
 * the debt, and is handed to purchase-issuer, which forwards it to customer-wallet. Dropping it
 * anywhere on that path makes the gateway choose the coupon's secrets, which a gateway set to
 * {@code server-chosen-secrets=refuse} answers with a 400 after the buyer has paid: the charge
 * completes and nothing is credited (staging, 2026-12-09).
 *
 * @param quotePubkey the wallet's NUT-20 quote key, 33-byte compressed hex
 * @param lockKey     {@code 02 || buyerPubkey}, the key the coupon is locked to
 */
public record HolderBlock(@JsonProperty("quote_pubkey") String quotePubkey,
                          @JsonProperty("lock_key") String lockKey) {

    /** The checkout metadata keys it rides under (Stripe session or the PayPal checkout row). */
    public static final String QUOTE_PUBKEY_METADATA = "holder_quote_pubkey";
    public static final String LOCK_KEY_METADATA = "holder_lock_key";

    private static final String COMPRESSED = "^0[23][0-9a-f]{64}$";

    /**
     * The block, normalised, if it is one purchase-issuer will accept for this buyer; null otherwise.
     * Same rule as purchase-issuer's {@code parseHolder}: a compressed quote key, the lock key exactly
     * {@code 02 || buyer}, and the two different. A bad block is dropped rather than refused: the
     * sale goes on as a legacy one, as it did before holder issuance existed.
     */
    public static HolderBlock normalised(HolderBlock raw, String buyerPubkey) {
        if (raw == null) {
            return null;
        }
        return normalised(raw.quotePubkey(), raw.lockKey(), buyerPubkey);
    }

    static HolderBlock normalised(String quotePubkey, String lockKey, String buyerPubkey) {
        if (quotePubkey == null || lockKey == null || buyerPubkey == null) {
            return null;
        }
        String quote = quotePubkey.trim().toLowerCase(Locale.ROOT);
        String lock = lockKey.trim().toLowerCase(Locale.ROOT);
        String buyer = buyerPubkey.trim().toLowerCase(Locale.ROOT);
        if (!quote.matches(COMPRESSED) || !lock.equals("02" + buyer) || quote.equals(lock)) {
            return null;
        }
        return new HolderBlock(quote, lock);
    }

    /** The block read back from checkout metadata, checked again against the recorded buyer. */
    public static HolderBlock fromMetadata(Map<String, String> metadata, String buyerPubkey) {
        if (metadata == null) {
            return null;
        }
        return normalised(metadata.get(QUOTE_PUBKEY_METADATA), metadata.get(LOCK_KEY_METADATA), buyerPubkey);
    }

    /** Adds the block to checkout metadata. */
    public void putInto(Map<String, String> metadata) {
        metadata.put(QUOTE_PUBKEY_METADATA, quotePubkey);
        metadata.put(LOCK_KEY_METADATA, lockKey);
    }
}
