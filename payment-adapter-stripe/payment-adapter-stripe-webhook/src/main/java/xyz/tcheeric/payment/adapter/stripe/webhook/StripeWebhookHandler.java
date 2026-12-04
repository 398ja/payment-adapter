package xyz.tcheeric.payment.adapter.stripe.webhook;

import xyz.tcheeric.payment.adapter.core.common.QuoteRef;
import xyz.tcheeric.payment.adapter.core.common.metrics.PaymentMetrics;
import xyz.tcheeric.payment.adapter.core.common.metrics.PaymentMetrics.Reason;
import xyz.tcheeric.payment.adapter.core.common.metrics.PaymentMetrics.Source;
import xyz.tcheeric.payment.adapter.core.common.metrics.PaymentMetrics.Status;
import xyz.tcheeric.payment.adapter.core.common.metrics.PaymentMetrics.WebhookOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.client.HttpClientErrorException;
import xyz.tcheeric.payment.adapter.core.client.PaymentClient;
import xyz.tcheeric.payment.adapter.core.client.QuoteClient;
import xyz.tcheeric.payment.adapter.core.model.entity.GatewayPayment;
import xyz.tcheeric.payment.adapter.core.model.entity.GatewayQuote;
import xyz.tcheeric.payment.adapter.core.model.entity.enums.State;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.ProcessedStripeWebhookEvent;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripeChargeAuthentication;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePaymentReference;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripeWebhookProcessingStatus;
import xyz.tcheeric.payment.adapter.core.model.repository.ProcessedStripeWebhookEventRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripeChargeAuthenticationRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePaymentReferenceRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.service.DefaultStripeWebhookSignatureVerifier;
import xyz.tcheeric.payment.adapter.stripe.webhook.service.StripeWebhookSignatureVerifier;
import xyz.tcheeric.payment.adapter.stripe.webhook.recurring.RecurringPlanService;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener;
import xyz.tcheeric.payment.adapter.webhook.exception.WebhookDuplicateException;
import xyz.tcheeric.payment.adapter.webhook.exception.WebhookParseException;
import xyz.tcheeric.payment.adapter.webhook.exception.WebhookProcessingException;
import xyz.tcheeric.payment.adapter.webhook.exception.WebhookSignatureException;
import xyz.tcheeric.payment.adapter.webhook.spi.WebhookHandler;
import xyz.tcheeric.payment.adapter.webhook.spi.WebhookResult;

@Slf4j
public class StripeWebhookHandler implements WebhookHandler<StripeWebhookPayload> {

    private static final String PAYMENT_TYPE = "stripe";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private ProcessedStripeWebhookEventRepository processedEventRepository;
    private StripePaymentReferenceRepository paymentReferenceRepository;
    private QuoteClient quoteClient;
    private PaymentClient paymentClient;
    private StripeWebhookSignatureVerifier signatureVerifier;

    /**
     * What to do when a coupon purchase is paid, or null in a deployment that
     * sells no coupons.
     *
     * <p>Optional injection, like the repositories above, because this module
     * loads via ServiceLoader SPI before Spring exists. Null is a legitimate
     * configuration — a mint-only deployment never sees a direct charge — but
     * it is NOT a licence to drop a purchase that does arrive; see
     * {@link #handlePaidPurchase}.
     */
    private StripePurchaseListener purchaseListener;

    /**
     * imani-deploy#210. Global registry by default, because this class is first built by
     * ServiceLoader before Spring exists; Spring replaces it with the application's registry.
     */
    private PaymentMetrics metrics = new PaymentMetrics();

    @Autowired(required = false)
    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry registry) {
        this.metrics = new PaymentMetrics(registry);
        this.metrics.preRegisterWebhooks(Source.CARD)
                .preRegister(Source.CARD, Status.SUCCEEDED, Status.FAILED, Status.REFUNDED, Status.DISPUTED,
                        Status.CANCELLED, Status.FRAUD_WARNING)
                .preRegisterCardAuthentication();
    }

    /**
     * How long a PROCESSING mark may stand before it is read as a crash and taken over (S5b).
     * Far above the slowest honest run: one DB transaction and a listener call, no network.
     */
    static final java.time.Duration DEFAULT_PROCESSING_STALE_AFTER = java.time.Duration.ofMinutes(2);

    private java.time.Duration processingStaleAfter = DEFAULT_PROCESSING_STALE_AFTER;

    void setProcessingStaleAfter(java.time.Duration processingStaleAfter) {
        this.processingStaleAfter = processingStaleAfter;
    }

    /**
     * No-arg constructor required by ServiceLoader SPI.
     * Repositories must be injected via {@code @Autowired} setters before handling webhooks.
     * In a non-Spring environment, {@link #handle} will throw until repositories are set.
     */
    public StripeWebhookHandler() {
        this.quoteClient = new QuoteClient();
        this.paymentClient = new PaymentClient();
        this.signatureVerifier = new DefaultStripeWebhookSignatureVerifier(
                System.getenv("STRIPE_WEBHOOK_SECRET"),
                parseTolerance(System.getenv("STRIPE_WEBHOOK_TOLERANCE_SECONDS"))
        );
        log.info("StripeWebhookHandler loaded via SPI; repositories will be injected by Spring context");
    }

    public StripeWebhookHandler(ProcessedStripeWebhookEventRepository processedEventRepository,
                                StripePaymentReferenceRepository paymentReferenceRepository,
                                QuoteClient quoteClient,
                                PaymentClient paymentClient,
                                StripeWebhookSignatureVerifier signatureVerifier) {
        this.processedEventRepository = processedEventRepository;
        this.paymentReferenceRepository = paymentReferenceRepository;
        this.quoteClient = quoteClient;
        this.paymentClient = paymentClient;
        this.signatureVerifier = signatureVerifier;
    }

    /** Where #352's 3DS results are kept. Null outside Spring, where they are only counted. */
    private StripeChargeAuthenticationRepository chargeAuthentications;

    @Autowired(required = false)
    public void setChargeAuthenticationRepository(StripeChargeAuthenticationRepository chargeAuthentications) {
        this.chargeAuthentications = chargeAuthentications;
    }

    @Autowired(required = false)
    public void setPurchaseListener(StripePurchaseListener purchaseListener) {
        this.purchaseListener = purchaseListener;
    }

    @Autowired(required = false)
    public void setProcessedEventRepository(ProcessedStripeWebhookEventRepository processedEventRepository) {
        this.processedEventRepository = processedEventRepository;
    }

    @Autowired(required = false)
    public void setPaymentReferenceRepository(StripePaymentReferenceRepository paymentReferenceRepository) {
        this.paymentReferenceRepository = paymentReferenceRepository;
    }

    @Autowired(required = false)
    public void setQuoteClient(QuoteClient quoteClient) {
        this.quoteClient = quoteClient;
    }

    @Autowired(required = false)
    public void setPaymentClient(PaymentClient paymentClient) {
        this.paymentClient = paymentClient;
    }

    /** Instalment plans. Null unless {@code stripe.recurring.enabled}. */
    private RecurringPlanService recurring;

    @Autowired(required = false)
    public void setRecurringPlans(RecurringPlanService recurring) {
        this.recurring = recurring;
    }

    @Autowired(required = false)
    public void setSignatureVerifier(StripeWebhookSignatureVerifier signatureVerifier) {
        this.signatureVerifier = signatureVerifier;
    }

    @Override
    public String getPaymentType() {
        return PAYMENT_TYPE;
    }

    @Override
    public StripeWebhookPayload parsePayload(HttpServletRequest request) throws WebhookParseException {
        String rawPayload = readBody(request);
        metrics.webhook(Source.CARD, WebhookOutcome.RECEIVED);
        if (StringUtils.isBlank(rawPayload)) {
            throw new WebhookParseException("Empty Stripe webhook payload");
        }

        try {
            JsonNode root = OBJECT_MAPPER.readTree(rawPayload);
            JsonNode eventObject = root.path("data").path("object");

            return StripeWebhookPayload.builder()
                    .eventId(requiredText(root, "id"))
                    .eventType(requiredText(root, "type"))
                    .eventTimestamp(Instant.ofEpochSecond(root.path("created").asLong(Instant.now().getEpochSecond())))
                    .rawPayload(rawPayload)
                    .quoteId(optionalText(eventObject.path("metadata").path("quote_id")))
                    .checkoutSessionId(resolveCheckoutSessionId(root.path("type").asText(), eventObject))
                    .subscriptionId(resolveSubscriptionId(root.path("type").asText(), eventObject))
                    .paymentIntentId(resolveText(eventObject, "payment_intent"))
                    .chargeId(resolveChargeId(root.path("type").asText(), eventObject))
                    .amountTotal(isInvoice(root.path("type").asText())
                            ? resolveInvoiceAmount(eventObject) : resolveAmount(eventObject))
                    .refundedAmountMinor(resolveRefundedAmount(eventObject))
                    .currency(optionalText(eventObject.path("currency")))
                    .livemode(root.path("livemode").asBoolean(false))
                    .status(optionalText(eventObject.path("status")))
                    .paymentStatus(optionalText(eventObject.path("payment_status")))
                    .declineCode(optionalText(eventObject.path("last_payment_error").path("decline_code")))
                    .errorCode(optionalText(eventObject.path("last_payment_error").path("code")))
                    // Top-level, not inside data.object: Stripe puts the account
                    // on the event because it describes whose event it is.
                    .connectedAccountId(optionalText(root.path("account")))
                    .metadata(readMetadata(isInvoice(root.path("type").asText())
                            ? invoiceSubscriptionMetadata(eventObject) : eventObject.path("metadata")))
                    .fraudType(optionalText(eventObject.path("fraud_type")))
                    .fraudActionable(eventObject.path("actionable").asBoolean(true))
                    .threeDSecureResult(optionalText(threeDSecure(eventObject).path("result")))
                    .threeDSecureVersion(optionalText(threeDSecure(eventObject).path("version")))
                    .authenticationFlow(optionalText(threeDSecure(eventObject).path("authentication_flow")))
                    .cardBrand(optionalText(eventObject.path("payment_method_details").path("card").path("brand")))
                    .cardLast4(optionalText(eventObject.path("payment_method_details").path("card").path("last4")))
                    .disputeId(isDispute(root.path("type").asText()) ? optionalText(eventObject.path("id")) : null)
                    .disputeReason(isDispute(root.path("type").asText()) ? optionalText(eventObject.path("reason")) : null)
                    .disputeEvidenceDueBy(isDispute(root.path("type").asText())
                            && eventObject.path("evidence_details").path("due_by").canConvertToLong()
                            && eventObject.path("evidence_details").path("due_by").asLong() > 0
                            ? Instant.ofEpochSecond(eventObject.path("evidence_details").path("due_by").asLong()) : null)
                    .build();
        } catch (IOException e) {
            throw new WebhookParseException("Failed to parse Stripe webhook payload", e);
        }
    }

    @Override
    public void validateSignature(StripeWebhookPayload payload, HttpServletRequest request) throws WebhookSignatureException {
        if (signatureVerifier == null) {
            throw new WebhookSignatureException("Stripe webhook handler is missing a signature verifier");
        }
        try {
            signatureVerifier.verify(payload.getRawPayload(), request.getHeader("Stripe-Signature"));
        } catch (WebhookSignatureException e) {
            metrics.webhook(Source.CARD, WebhookOutcome.SIGNATURE_REJECTED);
            throw e;
        }
        metrics.webhook(Source.CARD, WebhookOutcome.VERIFIED);
    }

    @Override
    public WebhookResult handle(StripeWebhookPayload payload) throws WebhookProcessingException, WebhookDuplicateException {
        long started = System.nanoTime();
        ensureDependencies();
        ProcessedStripeWebhookEvent eventRecord;
        try {
            eventRecord = startEventProcessing(payload);
        } catch (WebhookDuplicateException e) {
            // Counted as a webhook, never as a payment: a redelivery is not a second sale.
            metrics.webhook(Source.CARD, WebhookOutcome.DUPLICATE);
            RETRY.remove();
            throw e;
        } catch (WebhookProcessingException e) {
            // Refused before taking the mark (another delivery holds it). Answered 5xx, so it is a
            // failed webhook; the mark is NOT ours to set FAILED, and this is no payment outcome.
            metrics.webhook(Source.CARD, WebhookOutcome.FAILED);
            RETRY.remove();
            throw e;
        }

        try {
            WebhookResult result = dispatch(payload, eventRecord);
            metrics.webhook(Source.CARD, WebhookOutcome.PROCESSED);
            return result;
        } catch (WebhookDuplicateException e) {
            metrics.webhook(Source.CARD, WebhookOutcome.DUPLICATE);
            throw e;
        } catch (WebhookProcessingException e) {
            markFailed(eventRecord, e.getMessage());
            metrics.webhook(Source.CARD, WebhookOutcome.FAILED);
            throw e;
        } catch (Exception e) {
            markFailed(eventRecord, e.getMessage());
            metrics.webhook(Source.CARD, WebhookOutcome.FAILED);
            throw new WebhookProcessingException("Failed to process Stripe event " + payload.getEventId(), e);
        } finally {
            RETRY.remove();
            metrics.duration(Source.CARD, PaymentMetrics.Stage.WEBHOOK,
                    java.time.Duration.ofNanos(System.nanoTime() - started));
        }
    }

    /**
     * Whether the event being handled on this thread was seen before and FAILED (review of #268).
     *
     * <p>A failure that throws leaves the event FAILED and Stripe retries it for up to three days.
     * The payment failed once; each retry is another failed WEBHOOK, not another failed payment.
     * Set by {@link #startEventProcessing}, cleared when {@link #handle} returns.
     */
    private static final ThreadLocal<Boolean> RETRY = new ThreadLocal<>();

    /** Count a failed card payment, once per event: never again on Stripe's retries of it. */
    private void recordFailed(StripeWebhookPayload payload, Reason reason) {
        if (!Boolean.TRUE.equals(RETRY.get())) {
            metrics.record(Source.CARD, Status.FAILED, reason, payload.getCurrency());
        }
    }

    /**
     * Stripe's failure detail as a fixed {@link Reason}: {@code decline_code} first, then
     * {@code code}. Unknown codes are {@code OTHER}; no detail at all (an async session failure
     * carries none) stays {@code CARD_DECLINED}. Never the raw code, so cardinality stays bounded.
     */
    static Reason failureReason(StripeWebhookPayload payload) {
        String decline = payload.getDeclineCode();
        String code = payload.getErrorCode();
        if (StringUtils.isBlank(decline) && StringUtils.isBlank(code)) {
            return Reason.CARD_DECLINED;
        }
        Reason fromDecline = mapStripeCode(decline);
        if (fromDecline != null && fromDecline != Reason.CARD_DECLINED) {
            return fromDecline;
        }
        Reason fromCode = mapStripeCode(code);
        if (fromCode != null) {
            return fromCode;
        }
        return fromDecline != null ? fromDecline : Reason.OTHER;
    }

    private static Reason mapStripeCode(String code) {
        if (StringUtils.isBlank(code)) {
            return null;
        }
        return switch (code.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "card_declined", "generic_decline", "do_not_honor", "call_issuer", "card_not_supported",
                 "transaction_not_allowed", "not_permitted", "restricted_card" -> Reason.CARD_DECLINED;
            case "insufficient_funds", "card_velocity_exceeded", "withdrawal_count_limit_exceeded" ->
                    Reason.INSUFFICIENT_FUNDS;
            case "expired_card" -> Reason.EXPIRED_CARD;
            case "incorrect_cvc", "invalid_cvc" -> Reason.INCORRECT_CVC;
            case "authentication_required", "payment_intent_authentication_failure" ->
                    Reason.AUTHENTICATION_REQUIRED;
            case "fraudulent", "stolen_card", "lost_card", "pickup_card", "merchant_blacklist" -> Reason.FRAUDULENT;
            case "processing_error", "try_again_later", "issuer_not_available" -> Reason.PROCESSING_ERROR;
            default -> Reason.OTHER;
        };
    }

    /** The amount of an event, as a long, or null. */
    private static Long amountOf(StripeWebhookPayload payload) {
        return payload.getAmountTotal() == null ? null : payload.getAmountTotal().longValue();
    }

    private WebhookResult handleSuccessfulCheckout(StripeWebhookPayload payload,
                                                   ProcessedStripeWebhookEvent eventRecord) throws WebhookProcessingException {
        // A DIRECT charge is a stall selling a coupon, and this service has no
        // GatewayQuote for it — findPaymentReference below would throw before
        // any consequence ran. Branch first, on the account Stripe puts on the
        // event.
        //
        // A subscription-mode session is a PLAN, never a one-off purchase. Its first instalment's vouchers are
        // issued by the invoice.paid that follows, so recording the session as a purchase here would issue them
        // twice.
        if (RecurringPlanService.isPlanEvent(payload.getMetadata())) {
            return handlePlanSession(payload, eventRecord);
        }
        if (isPurchase(payload)) {
            return handlePaidPurchase(payload, eventRecord);
        }

        StripePaymentReference paymentReference = findPaymentReference(payload);
        String quoteId = resolveQuoteId(payload, paymentReference);

        validateReference(payload, paymentReference);

        boolean paymentSettled = "paid".equalsIgnoreCase(payload.getPaymentStatus());

        if (!paymentSettled && StripePaymentEvent.CHECKOUT_SESSION_COMPLETED.is(payload.getEventType())) {
            log.info("Checkout session completed with payment_status='{}' for quote_ref={}; deferring settlement to async_payment_succeeded",
                    payload.getPaymentStatus(), QuoteRef.of(quoteId));
            paymentReference.setStripeStatus(StringUtils.defaultIfBlank(payload.getPaymentStatus(), payload.getStatus()));
            paymentReference.setLivemode(payload.isLivemode());
            paymentReference.setLastEventId(payload.getEventId());
            paymentReference.setUpdatedAt(Instant.now());
            paymentReferenceRepository.save(paymentReference);
            markProcessed(eventRecord);
            return new WebhookResult(true, null, State.PENDING, Map.of("eventType", payload.getEventType(), "deferred", true));
        }

        GatewayQuote quote = getRequiredQuote(quoteId);
        GatewayPayment payment = getRequiredPayment(quoteId);

        validateAmountAndCurrency(payload, quote);

        if (!State.PAID.equals(quote.getState())) {
            quote.setState(State.PAID);
            quoteClient.updateQuote(quote);
        }

        payment.setState(State.PAID);
        payment.setPaidDate(Instant.now());
        payment.setPaymentId(resolvePaymentId(payload, paymentReference));
        payment.setWebhookProcessedAt(Instant.now());
        paymentClient.updatePayment(payment);

        paymentReference.setPaymentIntentId(resolvePaymentId(payload, paymentReference));
        paymentReference.setStripeStatus(StringUtils.defaultIfBlank(payload.getPaymentStatus(), payload.getStatus()));
        paymentReference.setLivemode(payload.isLivemode());
        paymentReference.setLastEventId(payload.getEventId());
        paymentReference.setUpdatedAt(Instant.now());
        paymentReferenceRepository.save(paymentReference);

        markProcessed(eventRecord);
        metrics.record(Source.CARD, Status.SUCCEEDED, Reason.NONE, payload.getCurrency(), amountOf(payload));
        return WebhookResult.success(payment.getPaymentId(), State.PAID);
    }

    private WebhookResult handleChargeRefunded(StripeWebhookPayload payload,
                                               ProcessedStripeWebhookEvent eventRecord) throws WebhookProcessingException {
        if (isPurchase(payload)) {
            return handleReversedPurchase(payload, eventRecord, false);
        }
        StripePaymentReference paymentReference = findPaymentReference(payload);
        paymentReference.setChargeId(defaultIfBlank(payload.getChargeId(), paymentReference.getChargeId()));
        paymentReference.setStripeStatus("refunded");
        metrics.record(Source.CARD, Status.REFUNDED, Reason.NONE, payload.getCurrency(),
                payload.getRefundedAmountMinor() != null ? Long.valueOf(payload.getRefundedAmountMinor()) : amountOf(payload));
        // Use amount_refunded (the actual refunded total), not the original charge amount.
        paymentReference.setRefundedAmountMinor(
                payload.getRefundedAmountMinor() != null ? payload.getRefundedAmountMinor() : payload.getAmountTotal());
        paymentReference.setLastEventId(payload.getEventId());
        paymentReference.setUpdatedAt(Instant.now());
        paymentReferenceRepository.save(paymentReference);
        markProcessed(eventRecord);
        return new WebhookResult(true, null, State.PAID, Map.of("eventType", payload.getEventType()));
    }

    private WebhookResult handleChargeDisputed(StripeWebhookPayload payload,
                                               ProcessedStripeWebhookEvent eventRecord) throws WebhookProcessingException {
        if (isPurchase(payload)) {
            return handleReversedPurchase(payload, eventRecord, true);
        }
        StripePaymentReference paymentReference = findPaymentReference(payload);
        paymentReference.setChargeId(defaultIfBlank(payload.getChargeId(), paymentReference.getChargeId()));
        paymentReference.setStripeStatus("disputed");
        metrics.record(Source.CARD, Status.DISPUTED, Reason.NONE, payload.getCurrency(), amountOf(payload));
        paymentReference.setDisputed(true);
        paymentReference.setLastEventId(payload.getEventId());
        paymentReference.setUpdatedAt(Instant.now());
        paymentReferenceRepository.save(paymentReference);
        markProcessed(eventRecord);
        return new WebhookResult(true, null, State.PAID, Map.of("eventType", payload.getEventType()));
    }

    /**
     * A dispute ended (imani-wallet#277). Only a card purchase acts on it: {@code status=won}
     * restores the voucher's backing, any other closing status (lost, warning_closed...) records it
     * as lost. A mint-quote payment has nothing to restore, so its closing is acknowledged.
     */
    private WebhookResult handleDisputeClosed(StripeWebhookPayload payload,
                                              ProcessedStripeWebhookEvent eventRecord) throws WebhookProcessingException {
        if (!isPurchase(payload) || purchaseListener == null) {
            return acknowledge(payload, eventRecord);
        }
        boolean won = "won".equalsIgnoreCase(payload.getStatus());
        try {
            purchaseListener.onPurchaseDisputeClosed(payload.getEventId(), payload.getPaymentIntentId(), won);
        } catch (Exception e) {
            throw new WebhookProcessingException(
                    "Purchase listener could not record " + payload.getEventType() + " " + payload.getEventId(), e);
        }
        markProcessed(eventRecord);
        return new WebhookResult(true, payload.getPaymentIntentId(), State.PAID,
                Map.of("eventType", payload.getEventType(), "purchase", true, "won", won));
    }

    /**
     * How a stall's card payment was authenticated (payment-adapter#352). Recorded per PaymentIntent,
     * whatever the order of events: {@code charge.succeeded} routinely beats the session that creates
     * the purchase row. A platform charge (a mint quote) is counted, not stored: no stall carries its
     * dispute. Idempotent: the row is keyed by PaymentIntent and holds Stripe's final answer.
     */
    private WebhookResult handleChargeSucceeded(StripeWebhookPayload payload,
                                                ProcessedStripeWebhookEvent eventRecord) throws WebhookProcessingException {
        if (isPurchase(payload) && StringUtils.isNotBlank(payload.getPaymentIntentId())) {
            if (chargeAuthentications == null) {
                log.warn("charge.succeeded {} on account {}: no StripeChargeAuthenticationRepository, 3DS result not kept",
                        payload.getEventId(), payload.getConnectedAccountId());
            } else {
                try {
                    StripeChargeAuthentication row = chargeAuthentications.findById(payload.getPaymentIntentId())
                            .orElseGet(StripeChargeAuthentication::new);
                    row.setPaymentIntentId(payload.getPaymentIntentId());
                    row.setChargeId(defaultIfBlank(payload.getChargeId(), row.getChargeId()));
                    row.setConnectedAccountId(payload.getConnectedAccountId());
                    row.setThreeDSecureResult(StringUtils.abbreviate(payload.getThreeDSecureResult(), 32));
                    row.setThreeDSecureVersion(StringUtils.abbreviate(payload.getThreeDSecureVersion(), 16));
                    row.setAuthenticationFlow(StringUtils.abbreviate(payload.getAuthenticationFlow(), 16));
                    row.setCardBrand(StringUtils.left(payload.getCardBrand(), 32));
                    row.setCardLast4(StringUtils.left(payload.getCardLast4(), 4));
                    row.setLivemode(payload.isLivemode());
                    row.setRecordedAt(Instant.now());
                    chargeAuthentications.save(row);
                } catch (RuntimeException e) {
                    throw new WebhookProcessingException(
                            "Could not record card authentication for " + payload.getEventId(), e);
                }
            }
        }
        markProcessed(eventRecord);
        metrics.cardAuthentication(PaymentMetrics.CardAuthentication.fromStripe(payload.getThreeDSecureResult()));
        return new WebhookResult(true, payload.getPaymentIntentId(), State.PAID,
                Map.of("eventType", payload.getEventType(), "threeDSecure",
                        StringUtils.defaultIfBlank(payload.getThreeDSecureResult(), "none")));
    }

    /**
     * The card issuer flagged a payment as likely fraud (payment-adapter#351). On a stall's purchase
     * the listener records it, and parks a purchase not yet minted; its voucher then verifies as
     * {@code at_risk}. A mint quote has no voucher to hold back, so it is only counted.
     *
     * <p>Acknowledged when nothing is listening: a retry would not change that. Refused (non-2xx, so
     * Stripe redelivers) only when recording failed.
     */
    private WebhookResult handleEarlyFraudWarning(StripeWebhookPayload payload,
                                                  ProcessedStripeWebhookEvent eventRecord) throws WebhookProcessingException {
        if (!isPurchase(payload)) {
            log.warn("Early fraud warning {} on a platform charge {} (no stall); acknowledged",
                    payload.getEventId(), payload.getChargeId());
        } else if (purchaseListener == null) {
            log.warn("Early fraud warning {} on account {} acknowledged: no StripePurchaseListener is configured",
                    payload.getEventId(), payload.getConnectedAccountId());
        } else {
            try {
                purchaseListener.onPurchaseFraudWarning(new StripePurchaseListener.FraudWarning(
                        payload.getEventId(),
                        payload.getPaymentIntentId(),
                        payload.getChargeId(),
                        payload.getConnectedAccountId(),
                        payload.getFraudType(),
                        payload.isFraudActionable()));
            } catch (Exception e) {
                throw new WebhookProcessingException(
                        "Purchase listener could not record " + payload.getEventType() + " " + payload.getEventId(), e);
            }
        }
        markProcessed(eventRecord);
        metrics.record(Source.CARD, Status.FRAUD_WARNING, Reason.NONE, payload.getCurrency());
        return new WebhookResult(true, payload.getPaymentIntentId(), State.PAID,
                Map.of("eventType", payload.getEventType(), "purchase", isPurchase(payload)));
    }

    /**
     * Exhaustive over {@link StripePaymentEvent} (#286): a type acted on here is a type the webhook
     * subscription check asks Stripe for. Anything else is acknowledged and ignored.
     */
    private WebhookResult dispatch(StripeWebhookPayload payload, ProcessedStripeWebhookEvent eventRecord)
            throws WebhookProcessingException {
        Optional<StripePaymentEvent> event = StripePaymentEvent.fromType(payload.getEventType());
        if (event.isEmpty()) {
            return acknowledge(payload, eventRecord);
        }
        return switch (event.get()) {
            case CHECKOUT_SESSION_COMPLETED, CHECKOUT_SESSION_ASYNC_PAYMENT_SUCCEEDED ->
                    handleSuccessfulCheckout(payload, eventRecord);
            case CHARGE_REFUNDED -> handleChargeRefunded(payload, eventRecord);
            case CHARGE_DISPUTE_CREATED -> handleChargeDisputed(payload, eventRecord);
            case CHARGE_DISPUTE_CLOSED -> handleDisputeClosed(payload, eventRecord);
            case CHARGE_SUCCEEDED -> handleChargeSucceeded(payload, eventRecord);
            case RADAR_EARLY_FRAUD_WARNING_CREATED -> handleEarlyFraudWarning(payload, eventRecord);
            // Not acted on, but the card's unhappy endings belong in the count.
            case CHECKOUT_SESSION_ASYNC_PAYMENT_FAILED, PAYMENT_INTENT_PAYMENT_FAILED -> {
                recordFailed(payload, failureReason(payload));
                yield acknowledge(payload, eventRecord);
            }
            case CHECKOUT_SESSION_EXPIRED -> {
                metrics.record(Source.CARD, Status.CANCELLED, Reason.EXPIRED, payload.getCurrency());
                // No money moved on an expired session, so with plans off this is simply acknowledged.
                if (recurring != null && RecurringPlanService.isPlanEvent(payload.getMetadata())) {
                    try {
                        recurring.checkoutExpired(payload);
                    } catch (RuntimeException e) {
                        throw new WebhookProcessingException("Could not close expired plan session", e);
                    }
                }
                yield acknowledge(payload, eventRecord);
            }
            case INVOICE_PAID -> handleInstalmentPaid(payload, eventRecord);
            case INVOICE_PAYMENT_FAILED, CUSTOMER_SUBSCRIPTION_DELETED -> handlePlanLifecycle(payload, eventRecord);
        };
    }

    private WebhookResult acknowledge(StripeWebhookPayload payload, ProcessedStripeWebhookEvent eventRecord) {
        markProcessed(eventRecord);
        return new WebhookResult(true, null, State.PENDING, Map.of("ignored", true, "eventType", payload.getEventType()));
    }

    private ProcessedStripeWebhookEvent startEventProcessing(StripeWebhookPayload payload)
            throws WebhookDuplicateException, WebhookProcessingException {
        Optional<ProcessedStripeWebhookEvent> existingEvent = processedEventRepository.findById(payload.getEventId());
        if (existingEvent.isPresent()) {
            ProcessedStripeWebhookEvent prior = existingEvent.get();
            StripeWebhookProcessingStatus status = prior.getProcessingStatus();
            if (status == StripeWebhookProcessingStatus.PROCESSED) {
                throw new WebhookDuplicateException("Stripe webhook already processed: " + payload.getEventId());
            }
            if (status == StripeWebhookProcessingStatus.PROCESSING) {
                // Card atomicity audit S5b. PROCESSING is committed BEFORE the work, so a
                // process that dies mid-event leaves it behind. Answering that with "duplicate"
                // (200) made Stripe stop retrying a paid purchase that was never recorded: a
                // LOSS. A PROCESSING row older than the work could possibly take is a crash, and
                // is taken over. A fresh one may still be running on another replica, so the
                // delivery is refused (non-2xx) and Stripe comes back later, rather than being
                // told the event is done when nobody knows that yet.
                Instant started = prior.getProcessingStartedAt();
                if (started != null && started.isAfter(Instant.now().minus(processingStaleAfter))) {
                    throw new WebhookProcessingException("Stripe webhook " + payload.getEventId()
                            + " is being processed elsewhere; retry later");
                }
                log.warn("Stripe webhook {} was left PROCESSING since {}; taking it over",
                        payload.getEventId(), started);
            }
        }

        // Present here means FAILED (or RECEIVED): this delivery is a retry of a known event.
        RETRY.set(existingEvent.isPresent());
        ProcessedStripeWebhookEvent event = existingEvent.orElseGet(ProcessedStripeWebhookEvent::new);
        event.setEventId(payload.getEventId());
        event.setEventType(payload.getEventType());
        event.setPayloadHash(hashPayload(payload.getRawPayload()));
        event.setLivemode(payload.isLivemode());
        event.setReceivedAt(defaultIfNull(event.getReceivedAt(), payload.getEventTimestamp()));
        event.setProcessingStatus(StripeWebhookProcessingStatus.PROCESSING);
        event.setProcessingStartedAt(Instant.now());
        event.setLastError(null);
        try {
            return processedEventRepository.save(event);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            // Review of #275: another delivery of this event inserted the mark first and may still
            // be working it, or may die before it commits a row. A 200 here would end Stripe's
            // retries on the strength of work nobody has finished (the S5b loss by another door).
            // A 5xx brings it back; by then the mark is PROCESSED (duplicate), fresh (5xx again)
            // or stale (taken over).
            throw new WebhookProcessingException("Stripe webhook " + payload.getEventId()
                    + " is being processed concurrently; retry later", e);
        }
    }

    private void markProcessed(ProcessedStripeWebhookEvent eventRecord) {
        eventRecord.setProcessingStatus(StripeWebhookProcessingStatus.PROCESSED);
        eventRecord.setProcessedAt(Instant.now());
        eventRecord.setLastError(null);
        processedEventRepository.save(eventRecord);
    }

    private void markFailed(ProcessedStripeWebhookEvent eventRecord, String errorMessage) {
        eventRecord.setProcessingStatus(StripeWebhookProcessingStatus.FAILED);
        eventRecord.setLastError(StringUtils.abbreviate(errorMessage, 1024));
        processedEventRepository.save(eventRecord);
    }

    /**
     * Is this a stall selling a coupon, rather than this service selling a mint
     * quote?
     *
     * <p>The account is the discriminator, and it is a reliable one: a purchase
     * is always a direct charge (see the gateway module's
     * {@code createPurchaseSession}), and a mint quote is always a platform
     * charge, so only a purchase carries an account on its event.
     */
    /**
     * The plan service, or a refusal when the event names a plan and plans are off. Ignoring such an event would
     * acknowledge a payment Imani cannot issue for; failing it keeps it unprocessed so Stripe redelivers and an
     * operator sees it. Returns null for an event that does not name a plan.
     */
    private RecurringPlanService planServiceFor(StripeWebhookPayload payload) throws WebhookProcessingException {
        if (recurring != null || !RecurringPlanService.isPlanEvent(payload.getMetadata())) {
            return recurring;
        }
        throw new WebhookProcessingException("Stripe event " + payload.getEventId()
                + " names an instalment plan but stripe.recurring is not enabled; refusing to acknowledge it");
    }

    private WebhookResult handlePlanSession(StripeWebhookPayload payload, ProcessedStripeWebhookEvent eventRecord)
            throws WebhookProcessingException {
        RecurringPlanService plans = planServiceFor(payload);
        try {
            plans.checkoutCompleted(payload);
        } catch (RuntimeException e) {
            throw new WebhookProcessingException("Could not link plan session " + payload.getCheckoutSessionId(), e);
        }
        markProcessed(eventRecord);
        return new WebhookResult(true, null, State.PENDING,
                Map.of("eventType", payload.getEventType(), "plan", true, "issued", false));
    }

    /**
     * An instalment was paid: record it as owed through the same listener a one-off purchase uses, then update the
     * plan. Order matters. The purchase is recorded first (paid means owed), the plan is updated second, and ending
     * a fixed-term plan is last, so a failure anywhere leaves the instalment recorded and only the rest is retried.
     */
    private WebhookResult handleInstalmentPaid(StripeWebhookPayload payload, ProcessedStripeWebhookEvent eventRecord)
            throws WebhookProcessingException {
        RecurringPlanService plans = planServiceFor(payload);
        if (plans == null) {
            return acknowledge(payload, eventRecord);
        }
        RecurringPlanService.Instalment instalment;
        try {
            instalment = plans.prepare(payload);
        } catch (RuntimeException e) {
            throw new WebhookProcessingException("Could not match instalment " + payload.getCheckoutSessionId(), e);
        }
        if (instalment == null) {
            return acknowledge(payload, eventRecord);
        }
        if (purchaseListener == null) {
            recordFailed(payload, Reason.NO_LISTENER);
            throw new WebhookProcessingException("Paid instalment on account " + payload.getConnectedAccountId()
                    + " but no StripePurchaseListener is configured; refusing to mark it processed");
        }
        try {
            purchaseListener.onPurchasePaid(instalment.purchase());
        } catch (Exception e) {
            throw new WebhookProcessingException("Purchase listener refused instalment " + payload.getEventId(), e);
        }
        try {
            plans.recorded(instalment.plan(), payload);
        } catch (RuntimeException e) {
            throw new WebhookProcessingException("Instalment " + payload.getEventId()
                    + " is recorded but its plan could not be updated; will retry", e);
        }
        markProcessed(eventRecord);
        metrics.record(Source.CARD, Status.SUCCEEDED, Reason.NONE, payload.getCurrency(), amountOf(payload));
        return new WebhookResult(true, instalment.purchase().paymentIntentId(), State.PAID,
                Map.of("eventType", payload.getEventType(), "purchase", true, "plan", true));
    }

    /** An instalment failed or a plan's subscription ended: bookkeeping only, nothing is issued. */
    private WebhookResult handlePlanLifecycle(StripeWebhookPayload payload, ProcessedStripeWebhookEvent eventRecord)
            throws WebhookProcessingException {
        RecurringPlanService plans = planServiceFor(payload);
        if (plans == null) {
            return acknowledge(payload, eventRecord);
        }
        try {
            if (StripePaymentEvent.INVOICE_PAYMENT_FAILED.is(payload.getEventType())) {
                plans.paymentFailed(payload);
            } else {
                plans.subscriptionEnded(payload);
            }
        } catch (RuntimeException e) {
            throw new WebhookProcessingException("Could not update plan for " + payload.getEventType(), e);
        }
        return acknowledge(payload, eventRecord);
    }

    private boolean isPurchase(StripeWebhookPayload payload) {
        return StringUtils.isNotBlank(payload.getConnectedAccountId());
    }

    /**
     * A stall's coupon was paid for. Hand it on, and record nothing here.
     *
     * <p>This service's job ends at "the money moved". Issuance belongs to a
     * listener, because minting needs custody of Nostr issuing keys and a
     * payments adapter should not acquire that.
     *
     * <p><b>No listener is a refusal, not a shrug.</b> A purchase reaching a
     * deployment that cannot act on it means a customer has paid and nobody
     * recorded the debt. Failing the event keeps it unprocessed, so Stripe
     * retries and the payment stays visible as unhandled rather than being
     * marked done and forgotten.
     */
    private WebhookResult handlePaidPurchase(StripeWebhookPayload payload,
                                             ProcessedStripeWebhookEvent eventRecord) throws WebhookProcessingException {
        if (!"paid".equalsIgnoreCase(payload.getPaymentStatus())
                && StripePaymentEvent.CHECKOUT_SESSION_COMPLETED.is(payload.getEventType())) {
            // Same deferral the mint path makes: an unpaid completed session is
            // an async method still in flight, and issuing against it would be
            // giving a coupon away before the money exists.
            log.info("Purchase checkout completed with payment_status='{}' on account={}; deferring to async_payment_succeeded",
                    payload.getPaymentStatus(), payload.getConnectedAccountId());
            markProcessed(eventRecord);
            return new WebhookResult(true, null, State.PENDING,
                    Map.of("eventType", payload.getEventType(), "purchase", true, "deferred", true));
        }

        if (purchaseListener == null) {
            recordFailed(payload, Reason.NO_LISTENER);
            throw new WebhookProcessingException(
                    "Paid coupon purchase on account " + payload.getConnectedAccountId()
                            + " but no StripePurchaseListener is configured; refusing to mark it processed");
        }

        try {
            purchaseListener.onPurchasePaid(new StripePurchaseListener.PaidPurchase(
                    payload.getEventId(),
                    payload.getCheckoutSessionId(),
                    payload.getPaymentIntentId(),
                    payload.getConnectedAccountId(),
                    payload.getAmountTotal() == null ? null : payload.getAmountTotal().longValue(),
                    payload.getCurrency(),
                    payload.getMetadata() == null ? Map.of() : payload.getMetadata(),
                    payload.isLivemode()));
        } catch (Exception e) {
            // Deliberately not marked processed. The obligation was not
            // recorded, so the customer has paid for nothing until Stripe
            // retries — losing that quietly is the one outcome ADR 0010 rules
            // out.
            throw new WebhookProcessingException(
                    "Purchase listener refused event " + payload.getEventId(), e);
        }

        markProcessed(eventRecord);
        // Counted only once the debt is recorded. A redelivery never reaches here: it was
        // turned away as a duplicate by startEventProcessing.
        metrics.record(Source.CARD, Status.SUCCEEDED, Reason.NONE, payload.getCurrency(), amountOf(payload));
        return new WebhookResult(true, payload.getPaymentIntentId(), State.PAID,
                Map.of("eventType", payload.getEventType(), "purchase", true));
    }

    /**
     * A refund or dispute on a coupon purchase (payment-adapter#267). A purchase has no
     * {@code StripePaymentReference}, so the mint path's look-up answered 500 and Stripe retried
     * it for three days, pushing the endpoint toward being disabled.
     *
     * <p>Always acknowledged when nothing is listening or the purchase is unknown: neither gets
     * better with a retry. Refused (non-2xx, so Stripe redelivers) only when recording failed.
     * A dispute's {@code payment_intent} sits on the dispute object, like a charge's.
     */
    private WebhookResult handleReversedPurchase(StripeWebhookPayload payload,
                                                 ProcessedStripeWebhookEvent eventRecord,
                                                 boolean disputed) throws WebhookProcessingException {
        if (purchaseListener == null) {
            log.warn("{} {} on account {} acknowledged: no StripePurchaseListener is configured",
                    payload.getEventType(), payload.getEventId(), payload.getConnectedAccountId());
        } else {
            try {
                purchaseListener.onPurchaseReversed(new StripePurchaseListener.ReversedPurchase(
                        payload.getEventId(),
                        payload.getPaymentIntentId(),
                        payload.getChargeId(),
                        payload.getConnectedAccountId(),
                        disputed || payload.getRefundedAmountMinor() == null
                                ? null : payload.getRefundedAmountMinor().longValue(),
                        payload.getAmountTotal() == null ? null : payload.getAmountTotal().longValue(),
                        disputed,
                        payload.getDisputeId(),
                        payload.getDisputeReason(),
                        payload.getDisputeEvidenceDueBy()));
            } catch (Exception e) {
                throw new WebhookProcessingException(
                        "Purchase listener could not record " + payload.getEventType() + " " + payload.getEventId(), e);
            }
        }
        markProcessed(eventRecord);
        // Same counters as the mint path (#268). Only reached once per event: a redelivery is
        // turned away as a duplicate by startEventProcessing.
        if (disputed) {
            metrics.record(Source.CARD, Status.DISPUTED, Reason.NONE, payload.getCurrency(), amountOf(payload));
        } else {
            metrics.record(Source.CARD, Status.REFUNDED, Reason.NONE, payload.getCurrency(),
                    payload.getRefundedAmountMinor() != null
                            ? Long.valueOf(payload.getRefundedAmountMinor()) : amountOf(payload));
        }
        return new WebhookResult(true, payload.getPaymentIntentId(), State.PAID,
                Map.of("eventType", payload.getEventType(), "purchase", true));
    }

    /** Session metadata, as a plain map. Empty rather than null when absent. */
    private Map<String, String> readMetadata(JsonNode metadata) {
        if (metadata == null || !metadata.isObject()) {
            return Map.of();
        }
        Map<String, String> values = new java.util.LinkedHashMap<>();
        metadata.fields().forEachRemaining(entry -> {
            String value = optionalText(entry.getValue());
            if (value != null) {
                values.put(entry.getKey(), value);
            }
        });
        return Map.copyOf(values);
    }

    private StripePaymentReference findPaymentReference(StripeWebhookPayload payload) throws WebhookProcessingException {
        return paymentReferenceRepository.findByCheckoutSessionId(payload.getCheckoutSessionId())
                .or(() -> paymentReferenceRepository.findByPaymentIntentId(payload.getPaymentIntentId()))
                .or(() -> paymentReferenceRepository.findByChargeId(payload.getChargeId()))
                .or(() -> paymentReferenceRepository.findByQuoteId(payload.getQuoteId()))
                .orElseThrow(() -> new WebhookProcessingException("Stripe payment reference not found for event " + payload.getEventId()));
    }

    private void validateAmountAndCurrency(StripeWebhookPayload payload, GatewayQuote quote) throws WebhookProcessingException {
        if (payload.getAmountTotal() != null && !payload.getAmountTotal().equals(quote.getAmount())) {
            recordFailed(payload, Reason.AMOUNT_MISMATCH);
            throw new WebhookProcessingException("Stripe amount mismatch for quote_ref=" + QuoteRef.of(quote.getQuoteId()));
        }
        if (StringUtils.isNotBlank(payload.getCurrency()) && !payload.getCurrency().equalsIgnoreCase(quote.getUnit())) {
            recordFailed(payload, Reason.CURRENCY_MISMATCH);
            throw new WebhookProcessingException("Stripe currency mismatch for quote_ref=" + QuoteRef.of(quote.getQuoteId()));
        }
    }

    private void validateReference(StripeWebhookPayload payload, StripePaymentReference paymentReference) throws WebhookProcessingException {
        if (StringUtils.isNotBlank(payload.getCheckoutSessionId())
                && !payload.getCheckoutSessionId().equals(paymentReference.getCheckoutSessionId())) {
            throw new WebhookProcessingException("Stripe checkout session mismatch for quote_ref=" + QuoteRef.of(paymentReference.getQuoteId()));
        }
    }

    private String resolveQuoteId(StripeWebhookPayload payload, StripePaymentReference paymentReference) {
        return StringUtils.defaultIfBlank(payload.getQuoteId(), paymentReference.getQuoteId());
    }

    private String resolvePaymentId(StripeWebhookPayload payload, StripePaymentReference paymentReference) {
        return defaultIfBlank(payload.getPaymentIntentId(), paymentReference.getPaymentIntentId());
    }

    private GatewayQuote getRequiredQuote(String quoteId) throws WebhookProcessingException {
        try {
            GatewayQuote quote = quoteClient.getByEntityId(quoteId);
            if (quote == null) {
                throw new WebhookProcessingException("Quote not found: " + QuoteRef.of(quoteId));
            }
            return quote;
        } catch (HttpClientErrorException e) {
            throw new WebhookProcessingException("Quote not found: " + QuoteRef.of(quoteId), e);
        }
    }

    private GatewayPayment getRequiredPayment(String quoteId) throws WebhookProcessingException {
        try {
            GatewayPayment payment = paymentClient.getByQuoteId(quoteId);
            if (payment == null) {
                throw new WebhookProcessingException("Payment not found for quote_ref=" + QuoteRef.of(quoteId));
            }
            return payment;
        } catch (HttpClientErrorException e) {
            throw new WebhookProcessingException("Payment not found for quote_ref=" + QuoteRef.of(quoteId), e);
        }
    }

    private void ensureDependencies() throws WebhookProcessingException {
        if (processedEventRepository == null) {
            throw new WebhookProcessingException("Stripe webhook handler requires ProcessedStripeWebhookEventRepository");
        }
        if (paymentReferenceRepository == null) {
            throw new WebhookProcessingException("Stripe webhook handler requires StripePaymentReferenceRepository");
        }
        if (quoteClient == null || paymentClient == null) {
            throw new WebhookProcessingException("Stripe webhook handler requires quote and payment clients");
        }
    }

    private String readBody(HttpServletRequest request) throws WebhookParseException {
        try {
            return new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new WebhookParseException("Failed to read Stripe webhook body", e);
        }
    }

    private String requiredText(JsonNode node, String fieldName) throws WebhookParseException {
        String value = optionalText(node.path(fieldName));
        if (StringUtils.isBlank(value)) {
            throw new WebhookParseException("Missing required Stripe webhook field: " + fieldName);
        }
        return value;
    }

    private String optionalText(JsonNode node) {
        return node.isMissingNode() || node.isNull() ? null : node.asText(null);
    }

    private String resolveText(JsonNode node, String fieldName) {
        return optionalText(node.path(fieldName));
    }

    private String resolveCheckoutSessionId(String eventType, JsonNode eventObject) {
        return switch (eventType) {
            case "checkout.session.completed", "checkout.session.async_payment_succeeded" -> optionalText(eventObject.path("id"));
            // An instalment has no Checkout Session. The INVOICE id takes its place as the ledger's unique key
            // (V25): one purchase row per paid invoice, whatever number of times the event is delivered.
            case "invoice.paid", "invoice.payment_failed" -> optionalText(eventObject.path("id"));
            default -> optionalText(eventObject.path("checkout_session"));
        };
    }

    private static boolean isInvoice(String eventType) {
        return eventType != null && eventType.startsWith("invoice.");
    }

    /** The invoice's paid amount. {@code amount_total} and {@code amount} are not on an invoice. */
    private Integer resolveInvoiceAmount(JsonNode invoice) {
        return invoice.hasNonNull("amount_paid") ? invoice.get("amount_paid").asInt() : null;
    }

    /**
     * The subscription's metadata, as snapshotted on the invoice. Newer API versions put it under
     * {@code parent.subscription_details}; older ones under {@code subscription_details}. The invoice's OWN
     * metadata is deliberately not read: it is not what Imani wrote.
     */
    private JsonNode invoiceSubscriptionMetadata(JsonNode invoice) {
        JsonNode newer = invoice.path("parent").path("subscription_details").path("metadata");
        return newer.isObject() ? newer : invoice.path("subscription_details").path("metadata");
    }

    /** The subscription an event belongs to, whichever shape the event has. Null for one-off payments. */
    private String resolveSubscriptionId(String eventType, JsonNode eventObject) {
        if (eventType == null) {
            return null;
        }
        if (eventType.startsWith("customer.subscription.")) {
            return optionalText(eventObject.path("id"));
        }
        if (eventType.startsWith("invoice.")) {
            String newer = optionalText(eventObject.path("parent").path("subscription_details").path("subscription"));
            return newer != null ? newer : optionalText(eventObject.path("subscription"));
        }
        // checkout.session.*: set only in subscription mode.
        return optionalText(eventObject.path("subscription"));
    }

    private String resolveChargeId(String eventType, JsonNode eventObject) {
        return switch (eventType) {
            case "charge.refunded", "charge.succeeded" -> optionalText(eventObject.path("id"));
            // A dispute is its own object (dp_...): its id is not the charge's, and would overwrite the
            // recorded charge id and miss the by-charge look-up (found by #353).
            case "charge.dispute.created", "charge.dispute.closed" -> optionalText(eventObject.path("charge"));
            // An early fraud warning is its own object (issfr_...); the charge it warns about is a field.
            case "radar.early_fraud_warning.created" -> optionalText(eventObject.path("charge"));
            default -> optionalText(eventObject.path("latest_charge"));
        };
    }

    /** A charge's {@code payment_method_details.card.three_d_secure}; missing on anything else. */
    private static boolean isDispute(String type) {
        return type != null && type.startsWith("charge.dispute.");
    }

    private static JsonNode threeDSecure(JsonNode eventObject) {
        return eventObject.path("payment_method_details").path("card").path("three_d_secure");
    }

    private Integer resolveAmount(JsonNode eventObject) {
        if (eventObject.hasNonNull("amount_total")) {
            return eventObject.get("amount_total").asInt();
        }
        if (eventObject.hasNonNull("amount")) {
            return eventObject.get("amount").asInt();
        }
        return null;
    }

    /**
     * Refunded total for charge.refunded events. Stripe's charge object carries
     * both {@code amount} (the original charge) and {@code amount_refunded} (the
     * cumulative refunded total). Use the latter so partial refunds record the
     * actual refunded amount rather than the full charge.
     */
    private Integer resolveRefundedAmount(JsonNode eventObject) {
        if (eventObject.hasNonNull("amount_refunded")) {
            return eventObject.get("amount_refunded").asInt();
        }
        return null;
    }

    private String hashPayload(String rawPayload) {
        try {
            MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");
            byte[] digest = messageDigest.digest(rawPayload.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder();
            for (byte currentByte : digest) {
                builder.append(String.format("%02x", currentByte));
            }
            return builder.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to hash Stripe webhook payload", e);
        }
    }

    private static final long DEFAULT_TOLERANCE_SECONDS = 300L;

    private static long parseTolerance(String toleranceValue) {
        if (StringUtils.isBlank(toleranceValue)) {
            return DEFAULT_TOLERANCE_SECONDS;
        }
        try {
            return Long.parseLong(toleranceValue);
        } catch (NumberFormatException e) {
            log.warn("Invalid STRIPE_WEBHOOK_TOLERANCE_SECONDS value '{}', using default {}s",
                    toleranceValue, DEFAULT_TOLERANCE_SECONDS);
            return DEFAULT_TOLERANCE_SECONDS;
        }
    }

    private static <T> T defaultIfNull(T value, T defaultValue) {
        return value == null ? defaultValue : value;
    }

    private static String defaultIfBlank(String value, String defaultValue) {
        return StringUtils.isBlank(value) ? defaultValue : value;
    }
}
