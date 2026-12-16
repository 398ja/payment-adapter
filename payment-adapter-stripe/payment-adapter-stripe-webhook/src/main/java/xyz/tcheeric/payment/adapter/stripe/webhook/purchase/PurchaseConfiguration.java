package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener;

/**
 * Wiring the purchase side into the application.
 *
 * <p>Everything here is optional configuration with a working default, except
 * the two secrets, which have none: a deployment that does not set them gets a
 * purchase API that refuses every request and a verifier that answers UNKNOWN.
 * Both refuse rather than allow, so forgetting to configure this is visible
 * immediately instead of at the first discharge.
 */
@Configuration
public class PurchaseConfiguration {

    /**
     * The bearer token the issuer presents.
     *
     * <p>No default. An empty token makes {@link PurchaseApiTokenFilter} refuse
     * everything, which is the correct behaviour for an unconfigured
     * deployment: loud, rather than open.
     */
    @Value("${purchase.api.token:}")
    private String apiToken;

    /**
     * The operator's token for {@code /resolve} (review of #280). Must differ from the issuer's;
     * unset (or equal) refuses every resolve, and nothing else changes.
     */
    @Value("${purchase.operator.token:}")
    private String operatorToken;

    /** Where to ask whether a coupon was really issued. */
    @Value("${purchase.gateway.base-url:}")
    private String gatewayBaseUrl;

    /**
     * This service's own Nostr key, hex.
     *
     * <p>Only for signing NIP-98 on the fulfilment check. It issues nothing and
     * holds no stall's authority, so its loss lets an attacker ask the gateway
     * about payment request ids they already have.
     */
    @Value("${purchase.gateway.private-key:}")
    private String gatewayPrivateKey;

    /**
     * The public keys this service registered under before {@link #gatewayPrivateKey}, during a
     * rollover (#288): comma-separated x-only hex. PUBLIC keys only. Empty outside a rollover.
     */
    @Value("${purchase.gateway.previous-pubkeys:}")
    private String gatewayPreviousPubkeys;

    /**
     * When {@link #gatewayPreviousPubkeys} stop counting, ISO-8601. Required with any previous key,
     * at most {@link PreviousGatewayKeys#MAX_WINDOW} ahead: a leaked old key never keeps authority.
     */
    @Value("${purchase.gateway.previous-pubkeys-until:}")
    private String gatewayPreviousPubkeysUntil;

    /**
     * Optional pinned cutoff for {@link #gatewayPreviousPubkeys}, ISO-8601: the instant the first
     * new-key boot logged. Only rows recorded no later than the earlier of this and the current boot
     * are vouched for by a previous key, so a restart inside the window does not widen it.
     */
    @Value("${purchase.gateway.previous-pubkeys-from:}")
    private String gatewayPreviousPubkeysFrom;

    /**
     * How long to wait on the gateway before treating the answer as unknown.
     *
     * <p>Short on purpose. A slow verification blocks a discharge, and an
     * unknown answer is safe — the debt simply stays owed and is retried.
     */
    @Value("${purchase.gateway.timeout-seconds:5}")
    private int gatewayTimeoutSeconds;

    /**
     * How long an issuer's claim on a purchase holds (imani-wallet#96).
     *
     * <p>Minutes, not seconds: a lapsed claim lets another worker mint again
     * under the same idempotency key, and that is only as safe as the
     * gateway's key store. Long enough that only a dead worker lets it lapse.
     */
    @Value("${purchase.claim.lease-seconds:600}")
    private long claimLeaseSeconds;

    /** Lapsed leases before a row is parked as stale_issuing (#273). */
    @Value("${purchase.claim.max-lease-expiries:3}")
    private int maxLeaseExpiries;

    /** purchase-issuer's base URL on the compose network, as staging names it (#293). */
    static final String DEFAULT_ISSUER_BASE_URL = "http://purchase-issuer:8791";

    /** How long to wait on purchase-issuer's readiness answer before refusing the checkout (#293). */
    @Value("${purchase.issuer.timeout-ms:2000}")
    private long issuerTimeoutMs;

    /** How long a stall's ready / not-ready answer is reused (#293). UNKNOWN is never reused. */
    @Value("${purchase.issuer.ready-cache-seconds:30}")
    private long issuerReadyCacheSeconds;

    /**
     * Readiness of a stall for card sales, asked of purchase-issuer before any Checkout Session
     * (payment-adapter#293).
     *
     * <p>{@code purchase.issuer.base-url} unset defaults to {@link #DEFAULT_ISSUER_BASE_URL} (the
     * staging compose name), EXCEPT under a {@code prod}/{@code production} profile, where an unset
     * URL stays empty and every card checkout answers 503: a production deployment must name its
     * issuer deliberately, and refusing is safer than guessing.
     */
    @Bean
    public StallReadinessClient stallReadinessClient(org.springframework.core.env.Environment env) {
        // The issuer's own token, so it answers readiness for one amount (gateway-customer#317).
        return new StallReadinessClient(issuerBaseUrl(env), apiToken, Duration.ofMillis(issuerTimeoutMs),
                Duration.ofSeconds(issuerReadyCacheSeconds), java.time.Clock.systemUTC());
    }

    static String issuerBaseUrl(org.springframework.core.env.Environment env) {
        String configured = env.getProperty("purchase.issuer.base-url");
        if (configured != null) {
            return configured.trim();
        }
        boolean prod = env.acceptsProfiles(org.springframework.core.env.Profiles.of("prod | production"));
        return prod ? "" : DEFAULT_ISSUER_BASE_URL;
    }

    @Bean
    public GatewayFulfilmentClient gatewayFulfilmentClient() {
        return new GatewayFulfilmentClient(
                gatewayBaseUrl, gatewayPrivateKey, Duration.ofSeconds(gatewayTimeoutSeconds));
    }

    /** Parsed once at boot: a malformed or unbounded rollover stops the service rather than guessing. */
    PreviousGatewayKeys previousGatewayKeys() {
        return PreviousGatewayKeys.parse(gatewayPreviousPubkeys, gatewayPreviousPubkeysUntil,
                gatewayPreviousPubkeysFrom, gatewayPrivateKey, java.time.Clock.systemUTC());
    }

    @Bean
    public PurchaseDischargeService purchaseDischargeService(
            StripePurchaseRepository purchases, GatewayFulfilmentClient fulfilment,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registry) {
        return new PurchaseDischargeService(purchases, fulfilment, Duration.ofSeconds(claimLeaseSeconds),
                maxLeaseExpiries)
                .withPreviousKeys(previousGatewayKeys())
                .withMetrics(new xyz.tcheeric.payment.adapter.core.common.metrics.PaymentMetrics(registry.getIfAvailable()));
    }

    /**
     * {@code /resolve}, with the live read in front of a retry (#286), routed by the row's processor
     * (ADR 0002): a PayPal row is read from PayPal, never Stripe. With Stripe off there is no
     * {@link LivePaymentCheck} bean, and every retry of a Stripe row fails closed (503).
     */
    @Bean
    public OperatorResolution operatorResolution(StripePurchaseRepository purchases,
            PurchaseDischargeService discharges, ObjectProvider<LivePaymentCheck> livePayments,
            ObjectProvider<ProcessorLivePaymentCheck> otherProcessors) {
        return new OperatorResolution(purchases, discharges, ProcessorLivePaymentCheck.routed(
                livePayments.getIfAvailable(LivePaymentCheck::unconfigured), otherProcessors.orderedStream().toList()));
    }

    /** imani-deploy#210: paid card purchases with no coupon confirmed yet. */
    @Bean
    public PaidUnissuedGauge paidUnissuedGauge(
            StripePurchaseRepository purchases,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registry) {
        return new PaidUnissuedGauge(purchases, registry.getIfAvailable());
    }

    /** Business metrics: imani_product_items / imani_product_value{product="gift"}. */
    @Bean
    public GiftBusinessGauge giftBusinessGauge(
            StripePurchaseRepository purchases,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registry) {
        return new GiftBusinessGauge(purchases, registry.getIfAvailable());
    }

    /** #273: card purchases waiting for a person, by reason. */
    @Bean
    public NeedsAttentionGauge needsAttentionGauge(
            StripePurchaseRepository purchases,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registry) {
        return new NeedsAttentionGauge(purchases, registry.getIfAvailable());
    }

    /** imani-wallet#570: abandoned drafts, the 400-day backstop and the backfill. */
    @Bean
    public GiftDataRetention giftDataRetention(StripePurchaseRepository purchases,
            ObjectProvider<xyz.tcheeric.payment.adapter.core.model.repository.PurchaseDraftRepository> drafts,
            @org.springframework.beans.factory.annotation.Value("${purchase.retention.abandoned-draft-days:30}") long abandonedDays,
            @org.springframework.beans.factory.annotation.Value("${purchase.retention.backstop-days:400}") long backstopDays) {
        return new GiftDataRetention(purchases, drafts.getIfAvailable(), Duration.ofDays(abandonedDays),
                Duration.ofDays(backstopDays), java.time.Clock.systemUTC());
    }

    /** Re-asks about ISSUED rows whose discharge could not be verified (PA-2). */
    @Bean
    public IssuedPurchaseRecheck issuedPurchaseRecheck(
            PurchaseDischargeService discharges, GatewayFulfilmentClient fulfilment) {
        return new IssuedPurchaseRecheck(discharges, fulfilment);
    }

    /**
     * The listener the webhook hands paid purchases to.
     *
     * <p>Its presence is what turns a paid coupon purchase from an error into a
     * recorded debt: without one, {@code StripeWebhookHandler} refuses the
     * event rather than marking it processed.
     */
    @Bean
    public StripePurchaseListener stripePurchaseListener(
            StripePurchaseRepository purchases, ConnectedStripeAccountRepository accounts,
            GatewayFulfilmentClient fulfilment,
            ObjectProvider<xyz.tcheeric.payment.adapter.core.model.repository.PurchaseDraftRepository> drafts,
            ObjectProvider<xyz.tcheeric.payment.adapter.core.model.repository.CardPaymentNoticeSentRepository> noticesSent,
            // The same value the checkout service stamps sessions with (StripeGatewayProperties).
            @org.springframework.beans.factory.annotation.Value("${stripe.environment:}") String environment,
            // imani-wallet#816: gateway-customer, whose event index the wallets' DM poll reads. Empty: off.
            @org.springframework.beans.factory.annotation.Value("${purchase.notify.index-url:}") String noticeIndexUrl,
            @org.springframework.beans.factory.annotation.Value("${purchase.shop-record.enabled:false}") boolean shopRecords) {
        return new RecordingPurchaseListener(purchases, accounts, fulfilment).withDrafts(drafts.getIfAvailable())
                .withEnvironment(environment)
                .withShopRecords(shopRecords)
                .withNotifier(NostrCardPaymentNotifier.configured(noticeIndexUrl, gatewayPrivateKey, fulfilment,
                        Duration.ofSeconds(gatewayTimeoutSeconds)))
                .withNoticeLedger(CardPaymentNotifier.NoticeLedger.of(noticesSent.getIfAvailable()));
    }

    /**
     * Registered against the purchase prefix ONLY.
     *
     * <p>Deliberately not a global filter. The webhook endpoints authenticate
     * themselves by Stripe signature and must keep working without a bearer
     * token, so widening this would break the thing that feeds the purchases.
     */
    @Bean
    public FilterRegistrationBean<PurchaseApiTokenFilter> purchaseApiTokenFilter() {
        FilterRegistrationBean<PurchaseApiTokenFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new PurchaseApiTokenFilter(apiToken, operatorToken));
        /*
         * Registered on EVERYTHING, and the filter decides.
         *
         * Registering on `/api/v1/purchases/*` looked tighter and was weaker:
         * the container matches that pattern against the decoded servlet path,
         * so a request the container routes to the controller by a path the
         * pattern does not match never reaches the filter at all. A filter that
         * is not invoked cannot refuse anything.
         *
         * Matching every request and returning early for the rest costs one
         * string comparison and removes a whole class of bypass.
         */
        registration.addUrlPatterns("/*");
        return registration;
    }
}
