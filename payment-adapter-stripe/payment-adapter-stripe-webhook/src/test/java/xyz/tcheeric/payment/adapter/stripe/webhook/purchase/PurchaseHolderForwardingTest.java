package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.ConnectedStripeAccount;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.gateway.model.StripeCheckoutSession;
import xyz.tcheeric.payment.adapter.stripe.gateway.service.StripeCheckoutService;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Staging 2026-12-09: a wallet card purchase was charged and never credited. The wallet sent its
 * holder block (custody Phase 3 item 13), this service dropped it, purchase-issuer asked
 * customer-wallet to choose the secrets, and customer-wallet (server-chosen-secrets=refuse)
 * answered 400 "This issuer must send a holder block". The row sat at NEEDS_ATTENTION/ISSUE_BLOCKED.
 *
 * <p>These follow the block from the wallet's request body to the debt purchase-issuer reads.
 */
class PurchaseHolderForwardingTest {

    private static final String STALL = "b".repeat(64);
    private static final String BUYER = "a".repeat(64);
    private static final String QUOTE_KEY = "03" + "c".repeat(64);
    private static final String LOCK_KEY = "02" + BUYER;
    private static final String ACCOUNT = "acct_1";

    private final ObjectMapper json = new ObjectMapper();
    private StripeCheckoutService checkout;
    private PurchaseCheckoutController controller;

    @BeforeEach
    void setUp() {
        ConnectedStripeAccountRepository accounts = mock(ConnectedStripeAccountRepository.class);
        checkout = mock(StripeCheckoutService.class);
        StallReadinessClient readiness = mock(StallReadinessClient.class);
        when(readiness.checkSale(eq(STALL), anyString(), anyLong())).thenReturn(StallReadinessClient.Readiness.ready());
        controller = new PurchaseCheckoutController(accounts, checkout, readiness);
        ReflectionTestUtils.setField(controller, "maxAmountMinor", 1_000_000L);
        ConnectedStripeAccount account = mock(ConnectedStripeAccount.class);
        when(account.isChargesEnabled()).thenReturn(true);
        when(account.getDefaultCurrency()).thenReturn("gbp");
        when(account.getStripeAccountId()).thenReturn(ACCOUNT);
        when(accounts.findByMerchantPubkey(STALL)).thenReturn(Optional.of(account));
        when(checkout.createPurchaseSession(anyString(), anyInt(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(StripeCheckoutSession.builder().sessionUrl("https://checkout.stripe.com/c/cs_test").build());
    }

    /** The wallet's Buy page body, exactly as imani-wallet src/lib/purchase.ts sends it. */
    private PurchaseCheckoutController.PurchaseRequest walletBody(String lockKey) throws Exception {
        String body = "{\"stallPubkey\":\"" + STALL + "\",\"amountMinor\":500,\"buyerPubkey\":\"" + BUYER + "\","
                + "\"holder\":{\"quote_pubkey\":\"" + QUOTE_KEY + "\",\"lock_key\":\"" + lockKey + "\"}}";
        return json.readValue(body, PurchaseCheckoutController.PurchaseRequest.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> sessionMetadata() {
        ArgumentCaptor<Map<String, String>> metadata = ArgumentCaptor.forClass(Map.class);
        verify(checkout).createPurchaseSession(anyString(), eq(500), eq("Voucher"), eq("gbp"), eq(ACCOUNT),
                eq(null), metadata.capture());
        return metadata.getValue();
    }

    private StripePurchase record(Map<String, String> metadata) {
        StripePurchaseRepository purchases = mock(StripePurchaseRepository.class);
        ConnectedStripeAccountRepository accounts = mock(ConnectedStripeAccountRepository.class);
        ConnectedStripeAccount account = new ConnectedStripeAccount();
        account.setMerchantPubkey(STALL);
        account.setStripeAccountId(ACCOUNT);
        when(accounts.findByStripeAccountId(ACCOUNT)).thenReturn(Optional.of(account));
        when(purchases.findByEventId("evt_1")).thenReturn(Optional.empty());
        new RecordingPurchaseListener(purchases, accounts, mock(GatewayFulfilmentClient.class))
                .onPurchasePaid(new StripePurchaseListener.PaidPurchase(
                        "evt_1", "cs_1", "pi_1", ACCOUNT, 500L, "gbp", metadata, true));
        ArgumentCaptor<StripePurchase> saved = ArgumentCaptor.forClass(StripePurchase.class);
        verify(purchases).save(saved.capture());
        return saved.getValue();
    }

    @Test
    void theWalletsHolderBlockReachesTheDebtPurchaseIssuerReads() throws Exception {
        ResponseEntity<?> response = controller.start(walletBody(LOCK_KEY));
        assertEquals(HttpStatus.OK, response.getStatusCode());

        Map<String, String> metadata = sessionMetadata();
        assertEquals(BUYER, metadata.get("buyer_pubkey"));
        assertEquals(QUOTE_KEY, metadata.get(HolderBlock.QUOTE_PUBKEY_METADATA));
        assertEquals(LOCK_KEY, metadata.get(HolderBlock.LOCK_KEY_METADATA));

        StripePurchase row = record(metadata);
        assertEquals(QUOTE_KEY, row.getHolderQuotePubkey());
        assertEquals(LOCK_KEY, row.getHolderLockKey());

        // What purchase-issuer's parseHolder reads: r.holder.quote_pubkey / r.holder.lock_key.
        JsonNode owed = json.valueToTree(PurchaseController.OwedPurchase.of(row));
        assertEquals(QUOTE_KEY, owed.path("holder").path("quote_pubkey").asText());
        assertEquals(LOCK_KEY, owed.path("holder").path("lock_key").asText());
    }

    @Test
    void aHolderThatDoesNotLockToTheBuyerIsDroppedAndTheSaleStillStarts() throws Exception {
        ResponseEntity<?> response = controller.start(walletBody("02" + "e".repeat(64)));
        assertEquals(HttpStatus.OK, response.getStatusCode());

        Map<String, String> metadata = sessionMetadata();
        assertFalse(metadata.containsKey(HolderBlock.QUOTE_PUBKEY_METADATA));
        StripePurchase row = record(metadata);
        assertNull(row.getHolderQuotePubkey());
        JsonNode owed = json.valueToTree(PurchaseController.OwedPurchase.of(row));
        assertEquals(true, owed.path("holder").isNull());
    }

    @Test
    void aBodyWithoutAHolderStaysALegacyPurchase() {
        controller.start(new PurchaseCheckoutController.PurchaseRequest(STALL, 500L, BUYER));
        assertEquals(Map.of("buyer_pubkey", BUYER), sessionMetadata());
    }
}
