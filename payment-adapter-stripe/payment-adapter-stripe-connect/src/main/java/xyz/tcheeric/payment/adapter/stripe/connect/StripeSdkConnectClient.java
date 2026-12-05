package xyz.tcheeric.payment.adapter.stripe.connect;

import com.stripe.exception.StripeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.stripe.model.Account;
import com.stripe.model.AccountLink;
import com.stripe.model.Event;
import com.stripe.net.OAuth;
import com.stripe.net.RequestOptions;
import com.stripe.net.Webhook;
import com.stripe.param.AccountCreateParams;
import com.stripe.param.AccountLinkCreateParams;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException;
import xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectExceptionCode;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;

public class StripeSdkConnectClient implements StripeConnectClient {

    private static final Logger log = LoggerFactory.getLogger(StripeSdkConnectClient.class);

    private final StripeGatewayProperties gatewayProperties;

    public StripeSdkConnectClient(StripeGatewayProperties gatewayProperties) {
        this.gatewayProperties = gatewayProperties;
    }

    @Override
    public StripeAccountSnapshot createConnectedAccount(String merchantPubkey, String country) {
        try {
            return toSnapshot(Account.create(
                    accountCreateParams(merchantPubkey, country), requestOptions()));
        } catch (StripeException e) {
            // Logged HERE because the exception's message never reaches anyone:
            // the REST layer answers a fixed "Failed to create Stripe connected
            // account" and the cause is dropped. Debugging a genuine 401 from
            // the API meant reproducing the call by hand with wget — the service
            // knew exactly what was wrong and said none of it.
            //
            // Stripe's own code and message are the whole diagnosis: an
            // authentication failure, a disabled capability and an unreachable
            // host are three different afternoons.
            logStripeFailure("create_connected_account", e);
            throw StripeConnectException.apiError("Failed to create Stripe connected account", e);
        }
    }

    /**
     * The account we ask Stripe for. Separate from the call that sends it so a
     * test can assert on the request without a live Stripe, which is the only
     * way the omission below is visible: a stubbed {@code Account.create}
     * returns whatever it was told to and stays green while the real request
     * asks for nothing.
     */
    AccountCreateParams accountCreateParams(String merchantPubkey, String country) {
        AccountCreateParams.Builder builder = AccountCreateParams.builder()
                // STANDARD, NOT EXPRESS. See ADR 0001, "Express accounts: reversed".
                // A Standard account is the stall's own Stripe account: the stall
                // pays Stripe's fees, Stripe bears negative balances, and Imani is
                // billed no Connect fees. A legacy Express account does the
                // opposite on all three, which contradicts "stalls only pay
                // Stripe's costs" and the no-float position.
                .setType(AccountCreateParams.Type.STANDARD)
                // CARD_PAYMENTS IS THE WHOLE POINT OF THIS ACCOUNT, and it has
                // to be asked for. Stripe requests no capability by default, so
                // an account created without this can show `charges_enabled`
                // while `card_payments` is `unrequested`.
                //
                // That flag is the trap. The wallet reads it, shows the stall
                // as ready, publishes acceptsCards, and every shopper gets a
                // Buy button. The direct charge then fails inside Stripe's own
                // hosted checkout, at confirm, with a 400 - after the buyer has
                // typed their card. Nothing on our side logs anything, because
                // nothing on our side is called.
                //
                // `transfers` is requested too, because Stripe refuses the
                // request without it: "Accounts do not currently support
                // `card_payments` without `transfers`" (400, seen on staging
                // 2026-11-28, which failed every Create a Stripe account). The
                // adapter still makes direct charges only and never moves money
                // from the platform to the account; the capability is asked
                // for because Stripe pairs them, not because it is used.
                .setCapabilities(AccountCreateParams.Capabilities.builder()
                        .setCardPayments(AccountCreateParams.Capabilities.CardPayments.builder()
                                .setRequested(true)
                                .build())
                        .setTransfers(AccountCreateParams.Capabilities.Transfers.builder()
                                .setRequested(true)
                                .build())
                        .build())
                .putMetadata("merchant_pubkey", merchantPubkey);
        if (country != null && !country.isBlank()) {
            builder.setCountry(country.toUpperCase(Locale.ROOT));
        }
        return builder.build();
    }

    @Override
    public StripeAccountSnapshot retrieveAccount(String stripeAccountId) {
        try {
            return toSnapshot(Account.retrieve(stripeAccountId, requestOptions()));
        } catch (StripeException e) {
            logStripeFailure("retrieve_account", e);
            // 404 is the obvious "gone". 403 with `account_invalid` is the SAME
            // SITUATION seen through Stripe's privacy rules: it will not confirm
            // whether an account it cannot show you exists at all, so a stored id
            // this key has no access to comes back as forbidden rather than
            // missing. Stripe's own message says "(or that account does not
            // exist)".
            //
            // Treating only 404 as recoverable left a stall permanently broken
            // after switching Stripe keys: StripeConnectService already deletes
            // the row and creates a fresh account for ACCOUNT_NOT_FOUND, and that
            // recovery simply never ran. Found by pointing a real sandbox key at
            // a database holding stripe-mock's account ids — every call answered
            // "Failed to retrieve Stripe account: acct_..." forever, with no way
            // forward from the UI.
            //
            // The two cases deserve the same answer because the useful question
            // is not "does it exist somewhere?" but "can this key act on it?" —
            // and if it cannot, the stored id is useless either way.
            if (isMissingOrInaccessible(e)) {
                throw StripeConnectException.accountNotFound(stripeAccountId, e);
            }
            throw StripeConnectException.apiError("Failed to retrieve Stripe account: " + stripeAccountId, e);
        }
    }

    /**
     * Whether Stripe is saying "that account is not yours to use".
     *
     * <p>Deliberately narrow on the 403: `account_invalid` is specifically an
     * unknown-or-inaccessible connected account, whereas a bare 403 could be a
     * revoked key or a permissions problem — recreating an account in response
     * to THOSE would be wrong, quietly abandoning a real account that is merely
     * temporarily unreachable.
     */
    private static boolean isMissingOrInaccessible(StripeException e) {
        Integer status = e.getStatusCode();
        if (status != null && status == 404) {
            return true;
        }
        return status != null && status == 403 && "account_invalid".equals(e.getCode());
    }

    @Override
    public String createOnboardingLink(String stripeAccountId, String returnUrl, String refreshUrl) {
        try {
            AccountLinkCreateParams params = AccountLinkCreateParams.builder()
                    .setAccount(stripeAccountId)
                    .setRefreshUrl(refreshUrl)
                    .setReturnUrl(returnUrl)
                    .setType(AccountLinkCreateParams.Type.ACCOUNT_ONBOARDING)
                    .build();
            AccountLink link = AccountLink.create(params, requestOptions());
            return link.getUrl();
        } catch (StripeException e) {
            logStripeFailure("create_onboarding_link", e);
            throw new StripeConnectException(
                    StripeConnectExceptionCode.ONBOARDING_LINK_FAILED,
                    "Failed to create Stripe onboarding link",
                    e);
        }
    }

    @Override
    public Event constructWebhookEvent(String payload, String signatureHeader, String webhookSecret) {
        try {
            return Webhook.constructEvent(payload, signatureHeader, webhookSecret);
        } catch (Exception e) {
            throw new StripeConnectException(
                    StripeConnectExceptionCode.WEBHOOK_SIGNATURE_INVALID,
                    "Invalid Stripe webhook signature",
                    e);
        }
    }

    @Override
    public java.util.Optional<PaymentIntentSnapshot> retrievePaymentIntent(String stripeAccountId,
                                                                          String paymentIntentId) {
        try {
            com.stripe.model.PaymentIntent intent = com.stripe.model.PaymentIntent.retrieve(
                    paymentIntentId,
                    gatewayProperties.requestOptions()
                            .setApiKey(gatewayProperties.getSecretKey())
                            .setStripeAccount(stripeAccountId)
                            .setConnectTimeout(5_000)
                            .setReadTimeout(10_000)
                            .setMaxNetworkRetries(1)
                            .build());
            return java.util.Optional.of(new PaymentIntentSnapshot(
                    intent.getId(),
                    intent.getStatus(),
                    intent.getAmount() == null ? 0L : intent.getAmount(),
                    intent.getCurrency(),
                    Boolean.TRUE.equals(intent.getLivemode())));
        } catch (StripeException e) {
            if (e.getStatusCode() != null && e.getStatusCode() == 404) {
                return java.util.Optional.empty();
            }
            logStripeFailure("retrieve_payment_intent", e);
            throw StripeConnectException.apiError("Failed to read PaymentIntent " + paymentIntentId, e);
        }
    }

    /** Dispute statuses that still take evidence. */
    static final java.util.Set<String> ANSWERABLE = java.util.Set.of("needs_response", "warning_needs_response");

    @Override
    public java.util.List<String> prefillDisputeEvidence(String stripeAccountId, String disputeId,
            java.util.Map<String, String> evidence) {
        com.stripe.net.RequestOptions options = gatewayProperties.requestOptions()
                .setApiKey(gatewayProperties.getSecretKey())
                .setStripeAccount(stripeAccountId)
                .setConnectTimeout(5_000)
                .setReadTimeout(15_000)
                .setMaxNetworkRetries(1)
                .build();
        try {
            com.stripe.model.Dispute dispute = com.stripe.model.Dispute.retrieve(disputeId, options);
            if (!ANSWERABLE.contains(dispute.getStatus())) {
                throw StripeConnectException.disputeNotOpen("The dispute is " + dispute.getStatus()
                        + " and no longer takes evidence.");
            }
            java.util.Map<String, Object> missing = missingEvidence(currentText(dispute.getEvidence()), evidence);
            if (missing.isEmpty()) {
                return java.util.List.of();
            }
            dispute.update(java.util.Map.of("evidence", missing, "submit", false), options);
            return java.util.List.copyOf(missing.keySet());
        } catch (StripeException e) {
            logStripeFailure("prefill_dispute_evidence", e);
            throw StripeConnectException.apiError("Failed to stage evidence on dispute " + disputeId, e);
        }
    }

    @Override
    public java.util.Optional<String> paymentEmail(String stripeAccountId, String paymentIntentId) {
        com.stripe.net.RequestOptions options = gatewayProperties.requestOptions()
                .setApiKey(gatewayProperties.getSecretKey())
                .setStripeAccount(stripeAccountId)
                .setConnectTimeout(5_000)
                .setReadTimeout(10_000)
                .setMaxNetworkRetries(1)
                .build();
        try {
            com.stripe.model.PaymentIntent pi = com.stripe.model.PaymentIntent.retrieve(paymentIntentId,
                    java.util.Map.of("expand", java.util.List.of("latest_charge")), options);
            com.stripe.model.Charge charge = pi.getLatestChargeObject();
            java.util.Optional<String> found = firstEmail(
                    charge == null || charge.getBillingDetails() == null ? null : charge.getBillingDetails().getEmail(),
                    charge == null ? null : charge.getReceiptEmail(),
                    pi.getReceiptEmail());
            if (found.isPresent()) {
                return found;
            }
            var sessions = com.stripe.model.checkout.Session.list(
                    java.util.Map.of("payment_intent", paymentIntentId, "limit", 1), options).getData();
            return sessions.isEmpty() || sessions.get(0).getCustomerDetails() == null
                    ? java.util.Optional.empty()
                    : firstEmail(sessions.get(0).getCustomerDetails().getEmail());
        } catch (StripeException e) {
            logStripeFailure("payment_email", e);
            return java.util.Optional.empty();
        }
    }

    /** The first value that looks like an email, trimmed. */
    static java.util.Optional<String> firstEmail(String... candidates) {
        for (String c : candidates) {
            if (c != null && c.strip().length() <= 320 && c.strip().matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
                return java.util.Optional.of(c.strip());
            }
        }
        return java.util.Optional.empty();
    }

    /** The text the dispute already holds in the fields the pack fills. */
    static java.util.Map<String, String> currentText(com.stripe.model.Dispute.Evidence e) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        if (e == null) {
            return out;
        }
        out.put("access_activity_log", e.getAccessActivityLog());
        out.put("customer_email_address", e.getCustomerEmailAddress());
        out.put("product_description", e.getProductDescription());
        out.put("refund_policy_disclosure", e.getRefundPolicyDisclosure());
        out.put("service_date", e.getServiceDate());
        out.put("uncategorized_text", e.getUncategorizedText());
        return out;
    }

    /**
     * The evidence fields Stripe holds no text for yet; anything the stall already wrote is kept. A
     * field this client cannot read back is never written, so nothing unseen is overwritten.
     */
    static java.util.Map<String, Object> missingEvidence(java.util.Map<String, String> current,
            java.util.Map<String, String> wanted) {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        wanted.forEach((field, text) -> {
            if (text == null || text.isBlank()) {
                return;
            }
            if (!current.isEmpty() && !current.containsKey(field)) {
                return;
            }
            String have = current.get(field);
            if (have == null || have.isBlank()) {
                out.put(field, text);
            }
        });
        return out;
    }

    /**
     * The per-call options every Stripe request here is made with.
     *
     * <p>Carries the api-base when one is configured, which is what lets the
     * Connect flows run against {@code stripe-mock} with no Stripe account. The
     * SDK's default is Stripe itself, so an unset property behaves exactly as
     * before.
     *
     * <p>Built through {@code StripeGatewayProperties#requestOptions()} rather
     * than RequestOptions.builder() directly, so this client cannot be the one
     * that forgets the api-base while its neighbours honour it. Set per-request
     * rather than via the global {@code Stripe.overrideApiBase}, which would
     * apply to every Stripe call in the JVM including other components'.
     *
     * <p>The override cannot name a non-local host: {@code StripeGatewayProperties}
     * refuses to start otherwise. Pointing production at a fake would make every
     * charge and payout appear to succeed while no money moved, and there is no
     * natural alarm for that.
     */
    /**
     * What Stripe actually said, at WARN.
     *
     * <p>Every catch block here throws an exception whose message is a fixed
     * sentence, and the REST layer surfaces only that. Stripe's own code, message
     * and status — the entire diagnosis — went nowhere. A key the API rejected
     * and a host that could not be reached produced identical output.
     *
     * <p>Includes the api-base, because "which Stripe is this talking to?" is the
     * first question when the answer is surprising and the only clue that a
     * developer is pointed at a mock. The API KEY is never logged.
     */
    private void logStripeFailure(String operation, StripeException e) {
        log.warn("stripe_connect_failed operation={} status={} code={} api_base={} message={}",
                operation,
                e.getStatusCode(),
                e.getCode(),
                gatewayProperties.isApiBaseOverridden() ? gatewayProperties.getApiBase() : "stripe",
                e.getMessage());
    }

    @Override
    public String oauthAuthorizeUrl(String clientId, String redirectUri, String state) {
        try {
            return OAuth.authorizeUrl(oauthAuthorizeParams(clientId, redirectUri, state), requestOptions());
        } catch (StripeException e) {
            logStripeFailure("oauth_authorize_url", e);
            throw StripeConnectException.apiError("Failed to build the Stripe authorization URL", e);
        }
    }

    /** The authorize request, separate so a test can pin it without a live Stripe. */
    Map<String, Object> oauthAuthorizeParams(String clientId, String redirectUri, String state) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", clientId);
        params.put("scope", "read_write");
        params.put("redirect_uri", redirectUri);
        params.put("state", state);
        return params;
    }

    @Override
    public String exchangeOAuthCode(String code) {
        try {
            String accountId = OAuth.token(
                    Map.of("grant_type", "authorization_code", "code", code), oauthTokenOptions())
                    .getStripeUserId();
            if (accountId == null || accountId.isBlank()) {
                throw StripeConnectException.apiError(
                        "Stripe's OAuth response carried no account id", null);
            }
            return accountId;
        } catch (StripeException e) {
            logStripeFailure("oauth_token", e);
            // A 4xx is Stripe saying the code is expired, used or not ours. The farm can only start again.
            if (e.getStatusCode() != null && e.getStatusCode() >= 400 && e.getStatusCode() < 500) {
                throw StripeConnectException.oauthCodeRejected(e);
            }
            throw StripeConnectException.apiError("Failed to exchange the Stripe authorization code", e);
        }
    }

    @Override
    public void deauthorize(String clientId, String stripeAccountId) {
        try {
            OAuth.deauthorize(Map.of("client_id", clientId, "stripe_user_id", stripeAccountId), requestOptions());
        } catch (StripeException e) {
            logStripeFailure("oauth_deauthorize", e);
            throw StripeConnectException.apiError("Failed to remove Imani from the Stripe account", e);
        }
    }

    /**
     * Zero network retries, on purpose. The SDK retries a failed call by default, and the token endpoint is not
     * idempotent: Stripe revokes the connection when an authorization code is consumed twice. A timeout that
     * Stripe had in fact processed, followed by a retry, would disconnect the farm it just connected.
     */
    RequestOptions oauthTokenOptions() {
        return gatewayProperties.requestOptions()
                .setApiKey(gatewayProperties.getSecretKey())
                .setMaxNetworkRetries(0)
                .build();
    }

    private RequestOptions requestOptions() {
        return gatewayProperties.requestOptions()
                .setApiKey(gatewayProperties.getSecretKey())
                .build();
    }

    StripeAccountSnapshot toSnapshot(Account account) {
        List<String> currentlyDue = account.getRequirements() == null || account.getRequirements().getCurrentlyDue() == null
                ? List.of()
                : account.getRequirements().getCurrentlyDue();
        boolean detailsSubmitted = Boolean.TRUE.equals(account.getDetailsSubmitted());
        return new StripeAccountSnapshot(
                account.getMetadata() == null ? null : account.getMetadata().get("merchant_pubkey"),
                account.getId(),
                detailsSubmitted && currentlyDue.isEmpty(),
                CardChargeCapability.canTakeCards(account),
                Boolean.TRUE.equals(account.getPayoutsEnabled()),
                detailsSubmitted,
                normalizeCurrency(account.getDefaultCurrency()),
                List.copyOf(currentlyDue),
                account.getRequirements() == null ? null : account.getRequirements().getDisabledReason(),
                account.getCountry(),
                Objects.toString(account.getEmail(), null),
                AccountControls.type(account),
                AccountControls.feePayer(account),
                AccountControls.lossesPayer(account),
                AccountControls.dashboardType(account)
        );
    }


    private String normalizeCurrency(String currency) {
        return currency == null ? null : currency.toLowerCase(Locale.ROOT);
    }
}
