package xyz.tcheeric.payment.adapter.stripe.connect;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.ConnectedStripeAccount;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripeChargeAuthentication;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.ConnectedStripeAccountRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripeChargeAuthenticationRepository;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.connect.model.DisputeEvidencePack;
import xyz.tcheeric.payment.adapter.stripe.connect.model.DisputeEvidencePack.Field;
import xyz.tcheeric.payment.adapter.stripe.connect.model.DisputeEvidencePack.Section;

/**
 * A stall's dispute evidence pack (payment-adapter#353): what payment-adapter knows about a disputed
 * card purchase, written out per Stripe evidence field, so the stall can paste it into its own Stripe
 * dashboard before the deadline. The stall is the seller of record on its own Standard account, so it
 * submits; nothing here talks to Stripe.
 *
 * <p>Read-only and built only from recorded facts. What payment-adapter cannot know (the voucher terms
 * shown at sale, mint redemption detail, a scrubbed buyer email) is listed in {@code gaps}, never
 * guessed. Sections are ordered by the dispute reason so the strongest evidence for it comes first.
 */
public class DisputeEvidenceService {

    private static final DateTimeFormatter WHEN =
            DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'UTC'", Locale.UK).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC);

    private final ConnectedStripeAccountRepository accounts;
    private final StripePurchaseRepository purchases;
    private final StripeChargeAuthenticationRepository authentications;
    private final Clock clock;
    private final StripeConnectClient stripe;

    public DisputeEvidenceService(ConnectedStripeAccountRepository accounts, StripePurchaseRepository purchases,
            StripeChargeAuthenticationRepository authentications, Clock clock) {
        this(accounts, purchases, authentications, clock, null);
    }

    public DisputeEvidenceService(ConnectedStripeAccountRepository accounts, StripePurchaseRepository purchases,
            StripeChargeAuthenticationRepository authentications, Clock clock, StripeConnectClient stripe) {
        this.accounts = accounts;
        this.purchases = purchases;
        this.authentications = authentications;
        this.clock = clock;
        this.stripe = stripe;
    }

    /** What a prefill staged on the dispute, and what it left because Stripe already held text there. */
    public record PrefillResult(
            @com.fasterxml.jackson.annotation.JsonProperty("dispute_id") String disputeId,
            @com.fasterxml.jackson.annotation.JsonProperty("filled") List<String> filled,
            @com.fasterxml.jackson.annotation.JsonProperty("kept") List<String> kept) {
    }

    /**
     * #353, flow step 5: stage the pack on the stall's own dispute ({@code disputes.update} on its
     * account, {@code submit=false}). The stall still reviews and submits in its Stripe dashboard.
     * Never overwrites evidence the dispute already holds.
     *
     * @return empty when the purchase is not this stall's (the caller answers 404)
     * @throws xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException
     *         {@code DISPUTE_NOT_OPEN} (409) when there is no open dispute, or it is past its deadline
     */
    public Optional<PrefillResult> prefill(String merchantPubkey, String reference) {
        return prefill(merchantPubkey, reference, List.of());
    }

    /**
     * A redemption the STALL's own wallet recorded (payment-adapter#353): the server never sees bearer
     * vouchers being spent, so this is the stall's word, and the text says so.
     *
     * @param at     when it was spent
     * @param amount how much, as the wallet showed it (e.g. {@code £15.00})
     */
    public record StallRedemption(
            @com.fasterxml.jackson.annotation.JsonProperty("at") Instant at,
            @com.fasterxml.jackson.annotation.JsonProperty("amount") String amount) {
    }

    /** The optional prefill body. */
    public record PrefillRequest(
            @com.fasterxml.jackson.annotation.JsonProperty("redemptions") List<StallRedemption> redemptions) {
    }

    static final int MAX_STALL_REDEMPTIONS = 50;
    private static final java.util.regex.Pattern AMOUNT =
            java.util.regex.Pattern.compile("[\\p{L}\\p{Sc}0-9 .,'\\u00a0-]{1,32}");

    /**
     * As {@link #prefill(String, String)}, adding the stall's own redemption records to
     * {@code access_activity_log}, labelled as the stall's records.
     *
     * @throws xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException
     *         {@code STALL_RECORDS_INVALID} (400) for more than {@value #MAX_STALL_REDEMPTIONS}, a missing or
     *         future time, a time before the payment, or an amount that is not plain money text
     */
    public Optional<PrefillResult> prefill(String merchantPubkey, String reference, List<StallRedemption> redemptions) {
        return prefill(merchantPubkey, reference, redemptions, null);
    }

    /** As above, naming the buyer's NIP-05 (see {@link #prepare(String, String, String)}). */
    public Optional<PrefillResult> prefill(String merchantPubkey, String reference, List<StallRedemption> redemptions,
            String buyerNip05) {
        List<StallRedemption> stallRecords = redemptions == null ? List.of() : redemptions;
        Optional<DisputeEvidencePack> found = prepare(merchantPubkey, reference, buyerNip05);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        DisputeEvidencePack pack = found.get();
        if (pack.disputeId() == null || !"open".equals(pack.disputeStatus())) {
            throw xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException.disputeNotOpen(
                    "There is no open dispute on this payment to send evidence to.");
        }
        if (pack.overdue()) {
            throw xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException.disputeNotOpen(
                    "The deadline to respond to this dispute has passed.");
        }
        if (stripe == null) {
            throw new IllegalStateException("No Stripe client to stage evidence with");
        }
        String account = accounts.findByMerchantPubkey(merchantPubkey).orElseThrow().getStripeAccountId();
        Map<String, String> fields = new java.util.LinkedHashMap<>();
        pack.sections().forEach(s -> fields.put(s.stripeField(), s.text()));
        String records = stallRecordsText(stallRecords,
                purchases.findByPaymentIntentId(reference).map(StripePurchase::getCreatedAt).orElse(null));
        if (records != null) {
            fields.merge(Field.ACCESS_ACTIVITY_LOG.stripeName(), records, (a, b) -> a + "\n\n" + b);
        }
        List<String> filled = stripe.prefillDisputeEvidence(account, pack.disputeId(), fields);
        List<String> kept = fields.keySet().stream().filter(f -> !filled.contains(f)).toList();
        return Optional.of(new PrefillResult(pack.disputeId(), filled, kept));
    }

    /** The stall's redemptions as text, oldest first, or null when there are none. */
    String stallRecordsText(List<StallRedemption> redemptions, Instant paidAt) {
        if (redemptions.isEmpty()) {
            return null;
        }
        if (redemptions.size() > MAX_STALL_REDEMPTIONS) {
            throw xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException.stallRecordsInvalid(
                    "At most " + MAX_STALL_REDEMPTIONS + " redemptions can be sent.");
        }
        Instant now = clock.instant();
        for (StallRedemption r : redemptions) {
            if (r == null || r.at() == null || r.at().isAfter(now.plusSeconds(300))
                    || (paidAt != null && r.at().isBefore(paidAt.minusSeconds(300)))) {
                throw xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException.stallRecordsInvalid(
                        "Each redemption needs a time between the payment and now.");
            }
            if (r.amount() == null || !AMOUNT.matcher(r.amount()).matches()) {
                throw xyz.tcheeric.payment.adapter.stripe.connect.exception.StripeConnectException.stallRecordsInvalid(
                        "Each redemption needs an amount such as \"£15.00\".");
            }
        }
        StringBuilder text = new StringBuilder("Redemptions recorded by this business's own Imani wallet"
                + " (its records, not the payment service's):");
        redemptions.stream().sorted(java.util.Comparator.comparing(StallRedemption::at))
                .forEach(r -> text.append("\n").append(WHEN.format(r.at())).append(": ").append(r.amount().strip())
                        .append(" spent at this business"));
        return text.toString();
    }

    /**
     * @param merchantPubkey the authenticated stall, never taken from the request body
     * @param reference      the purchase's {@code pi_…}
     * @return empty when the stall has no account, or the purchase is not one of its own: the caller
     *         answers 404 either way, so another stall's purchase is indistinguishable from none
     */
    public Optional<DisputeEvidencePack> prepare(String merchantPubkey, String reference) {
        return prepare(merchantPubkey, reference, null);
    }

    private static final java.util.regex.Pattern NIP05 =
            java.util.regex.Pattern.compile("[a-z0-9._-]{1,64}@[a-z0-9.-]{1,253}\\.[a-z]{2,63}");

    /**
     * As {@link #prepare(String, String)}, with the buyer's NIP-05 name when merchant-service found one
     * for the pack's {@code buyer_pubkey}. Used only for a purchase made in the Imani app (the buyer's
     * own wallet key is known) and only when it is a well-formed lowercase name; otherwise ignored.
     */
    public Optional<DisputeEvidencePack> prepare(String merchantPubkey, String reference, String buyerNip05) {
        if (reference == null || !reference.matches("pi_[A-Za-z0-9_]{1,250}")) {
            return Optional.empty();
        }
        Optional<String> account = accounts.findByMerchantPubkey(merchantPubkey)
                .map(ConnectedStripeAccount::getStripeAccountId);
        if (account.isEmpty()) {
            return Optional.empty();
        }
        return purchases.findByPaymentIntentId(reference)
                .filter(p -> account.get().equals(p.getConnectedAccountId()))
                .map(p -> assemble(p, authentications == null ? null
                        : authentications.findById(reference).orElse(null), account.get(), buyerNip05));
    }

    DisputeEvidencePack assemble(StripePurchase p, StripeChargeAuthentication auth) {
        return assemble(p, auth, null, null);
    }

    /**
     * The buyer's own wallet key, for a purchase made in the Imani app (no gift delivery: the voucher
     * went to the buyer). Null for a gift, where the recipient is someone else.
     */
    static String buyerKey(StripePurchase p) {
        String kind = p.getDeliveryKind();
        boolean ownWallet = kind == null || "self".equalsIgnoreCase(kind);
        String key = p.getRecipientPubkey();
        return ownWallet && key != null && key.matches("[0-9a-fA-F]{64}") ? key.toLowerCase(Locale.ROOT) : null;
    }

    /**
     * @param account    the stall's Stripe account, to read the buyer's email from the payment when Imani
     *                   holds none; null skips Stripe
     * @param buyerNip05 see {@link #prepare(String, String, String)}
     */
    DisputeEvidencePack assemble(StripePurchase p, StripeChargeAuthentication auth, String account, String buyerNip05) {
        String buyer = buyerKey(p);
        String nip05 = buyer != null && buyerNip05 != null && NIP05.matcher(buyerNip05).matches() ? buyerNip05 : null;
        Instant now = clock.instant();
        List<String> gaps = new ArrayList<>();
        Map<Field, String> text = new EnumMap<>(Field.class);
        String money = money(p.getAmountMinor(), p.getCurrency());

        text.put(Field.PRODUCT_DESCRIPTION, "A prepaid digital voucher for " + money + ", sold by this business and"
                + " issued as electronic cash held in an Imani wallet (the buyer's, or a recipient the buyer chose)."
                + " The value issued equals the amount paid: " + money + "."
                + (p.getVoucherId() != null ? " Voucher id: " + p.getVoucherId() + "." : " The voucher has not been issued yet.")
                + (p.getRecurringPlanId() != null ? " One instalment of a payment plan the buyer chose." : ""));

        text.put(Field.SERVICE_DATE, p.getCreatedAt() == null ? "" : DAY.format(p.getCreatedAt()));
        if (p.getCreatedAt() == null) {
            gaps.add("The payment date is not recorded; take it from the payment in your Stripe dashboard.");
        }

        String payment = receipt(p, auth, money, gaps);
        text.put(Field.ACCESS_ACTIVITY_LOG, activity(p, gaps)
                + (buyer == null ? "" : " The buyer paid in the Imani app from their own wallet, whose Nostr public key is "
                        + Npub.of(buyer) + " (hex " + buyer + ")"
                        + (nip05 == null ? "" : ", NIP-05 name " + nip05)
                        + "; the voucher was delivered to that wallet."));

        text.put(Field.REFUND_POLICY_DISCLOSURE, "Refunds are made when the voucher is returned unspent, so the value cannot be"
                + " both kept and refunded."
                + (p.getRefundedAmountMinor() != null && p.getRefundedAmountMinor() > 0
                        ? " A refund of " + money(p.getRefundedAmountMinor(), p.getCurrency()) + " has been made."
                        : " No refund is recorded for this payment."));
        gaps.add("Attach the voucher terms the buyer saw at checkout as the refund policy file: Imani does not yet"
                + " keep a copy of the terms in force at the time of sale.");

        // Imani's copy (a gift's sender email) first; otherwise the email the buyer gave Stripe for this
        // payment, read now from the stall's own account and not stored (an app purchase, or a scrubbed gift).
        Optional<String> email = Optional.ofNullable(p.getBuyerEmail());
        if (email.isEmpty() && stripe != null && account != null) {
            email = stripe.paymentEmail(account, p.getPaymentIntentId());
        }
        if (email.isPresent()) {
            text.put(Field.CUSTOMER_EMAIL_ADDRESS, email.get());
        } else if (p.getScrubbedAt() != null) {
            gaps.add("The buyer's email was deleted on " + DAY.format(p.getScrubbedAt())
                    + " under Imani's data retention; use the email on the payment in your Stripe dashboard.");
        } else {
            gaps.add("No buyer email was found on this payment; if your Stripe dashboard shows one, add it.");
        }

        // Stripe's receipt is a file field, so the payment and its card authentication lead the free text.
        text.put(Field.UNCATEGORIZED_TEXT, "Payment and card authentication: " + payment + "\n\nTimeline:\n"
                + timeline(p, auth));
        gaps.add("The payment service does not see when the voucher was spent. If the buyer spent it with you,"
                + " your Imani wallet's records of those payments are added when you send this to Stripe from the app.");

        List<Section> sections = new ArrayList<>();
        for (Field f : order(p.getDisputeReason())) {
            String t = text.get(f);
            if (t != null && !t.isBlank()) {
                sections.add(new Section(f.stripeName(), f.title(), t));
            }
        }
        Instant due = p.getDisputeEvidenceDueBy();
        return new DisputeEvidencePack(p.getPaymentIntentId(), p.getDisputeId(), p.getDisputeReason(),
                p.getDisputeStatus() == null ? null : p.getDisputeStatus().name().toLowerCase(Locale.ROOT),
                due, due != null && !now.isBefore(due), sections, plainText(p, due, sections, gaps), gaps, buyer);
    }

    /** The strongest evidence for the reason first (#353). */
    static List<Field> order(String reason) {
        String r = reason == null ? "" : reason;
        return switch (r) {
            case "fraudulent" -> List.of(Field.UNCATEGORIZED_TEXT, Field.ACCESS_ACTIVITY_LOG,
                    Field.CUSTOMER_EMAIL_ADDRESS, Field.PRODUCT_DESCRIPTION, Field.SERVICE_DATE,
                    Field.REFUND_POLICY_DISCLOSURE);
            case "product_not_received" -> List.of(Field.ACCESS_ACTIVITY_LOG, Field.SERVICE_DATE,
                    Field.PRODUCT_DESCRIPTION, Field.UNCATEGORIZED_TEXT, Field.REFUND_POLICY_DISCLOSURE,
                    Field.CUSTOMER_EMAIL_ADDRESS);
            default -> List.of(Field.PRODUCT_DESCRIPTION, Field.UNCATEGORIZED_TEXT, Field.REFUND_POLICY_DISCLOSURE,
                    Field.SERVICE_DATE, Field.ACCESS_ACTIVITY_LOG, Field.CUSTOMER_EMAIL_ADDRESS);
        };
    }

    private static String receipt(StripePurchase p, StripeChargeAuthentication auth, String money, List<String> gaps) {
        StringBuilder b = new StringBuilder("Paid " + money + " by card");
        if (auth != null && auth.getCardBrand() != null) {
            b.append(" (").append(auth.getCardBrand());
            if (auth.getCardLast4() != null) {
                b.append(" ending ").append(auth.getCardLast4());
            }
            b.append(')');
        }
        b.append(p.getCreatedAt() == null ? "" : " on " + WHEN.format(p.getCreatedAt()))
                .append(". Stripe payment: ").append(p.getPaymentIntentId()).append('.');
        if (auth == null) {
            gaps.add("No card authentication record: this payment predates 3D Secure recording, or its"
                    + " charge.succeeded event was not received.");
        } else if (auth.isLiabilityShifted()) {
            b.append(" The cardholder was authenticated by their bank with 3D Secure")
                    .append(auth.getThreeDSecureVersion() == null ? "" : " " + auth.getThreeDSecureVersion())
                    .append(auth.getAuthenticationFlow() == null ? "" : " (" + auth.getAuthenticationFlow() + ")")
                    .append(", which moves fraud liability to the card issuer.");
        } else if (auth.getThreeDSecureResult() != null) {
            b.append(" 3D Secure result: ").append(auth.getThreeDSecureResult()).append('.');
        } else {
            b.append(" 3D Secure did not run for this payment.");
        }
        return b.toString();
    }

    private static String activity(StripePurchase p, List<String> gaps) {
        StringBuilder b = new StringBuilder();
        if (p.getVoucherId() == null) {
            b.append("The voucher has not been issued.");
        } else {
            b.append("Voucher ").append(p.getVoucherId()).append(" was issued");
            if (p.getVoucherIssuedAt() != null) {
                b.append(" on ").append(WHEN.format(p.getVoucherIssuedAt()));
            }
            if (p.getRecipientPubkey() != null) {
                b.append(" to the wallet key ").append(shortKey(p.getRecipientPubkey()));
            } else if (p.getDeliveryKind() != null) {
                b.append(" for delivery by ").append(p.getDeliveryKind());
            }
            b.append(". Imani vouchers are bearer value: once issued, only the holder of that wallet can spend it.");
        }
        if (p.getGiftOutcome() != null) {
            b.append(' ').append(switch (p.getGiftOutcome()) {
                case CLAIMED -> "The recipient claimed or spent it in full";
                case PARTLY_USED -> "The recipient spent part of it"
                        + (p.getGiftRemainingMinor() == null ? ""
                        : ", leaving " + money(p.getGiftRemainingMinor(), p.getCurrency()));
                case EXPIRED -> "It was not claimed within its window";
                case RETURNED -> "It was returned unclaimed to the buyer";
            }).append(p.getGiftOutcomeAt() == null ? "." : " (" + WHEN.format(p.getGiftOutcomeAt()) + ").");
        }
        if (p.getVoucherId() == null && p.getGiftOutcome() == null) {
            gaps.add("Nothing was delivered yet, so there is no delivery or use to show.");
        }
        return b.toString();
    }

    private static String timeline(StripePurchase p, StripeChargeAuthentication auth) {
        List<String> lines = new ArrayList<>();
        if (p.getCreatedAt() != null) {
            lines.add(WHEN.format(p.getCreatedAt()) + ": paid " + money(p.getAmountMinor(), p.getCurrency()));
        }
        if (auth != null && auth.getRecordedAt() != null) {
            lines.add(WHEN.format(auth.getRecordedAt()) + ": card charge confirmed by Stripe");
        }
        if (p.getVoucherId() != null) {
            lines.add((p.getVoucherIssuedAt() == null ? "" : WHEN.format(p.getVoucherIssuedAt()) + ": ")
                    + "voucher " + p.getVoucherId() + " issued");
        }
        if (p.getGiftOutcomeAt() != null && p.getGiftOutcome() != null) {
            lines.add(WHEN.format(p.getGiftOutcomeAt()) + ": " + p.getGiftOutcome().name().toLowerCase(Locale.ROOT)
                    .replace('_', ' '));
        }
        if (p.getFraudWarningAt() != null) {
            lines.add(WHEN.format(p.getFraudWarningAt()) + ": card issuer early fraud warning"
                    + (p.getFraudWarningType() == null ? "" : " (" + p.getFraudWarningType() + ")"));
        }
        if (p.getReversedAt() != null) {
            lines.add(WHEN.format(p.getReversedAt()) + ": " + (p.isDisputed() || p.getDisputeStatus() != null
                    ? "dispute opened" : "refunded"));
        }
        return String.join("\n", lines);
    }

    private static String plainText(StripePurchase p, Instant due, List<Section> sections, List<String> gaps) {
        StringBuilder b = new StringBuilder("Dispute evidence for ").append(p.getPaymentIntentId());
        if (p.getDisputeId() != null) {
            b.append(" (dispute ").append(p.getDisputeId()).append(')');
        }
        b.append('\n');
        if (p.getDisputeReason() != null) {
            b.append("Reason: ").append(p.getDisputeReason()).append('\n');
        }
        if (due != null) {
            b.append("Respond in your Stripe dashboard by ").append(WHEN.format(due)).append('\n');
        }
        for (Section s : sections) {
            b.append("\n## ").append(s.title()).append(" (").append(s.stripeField()).append(")\n")
                    .append(s.text()).append('\n');
        }
        if (!gaps.isEmpty()) {
            b.append("\n## Not included, add it yourself\n");
            gaps.forEach(g -> b.append("- ").append(g).append('\n'));
        }
        return b.toString();
    }

    static String shortKey(String hex) {
        return hex.length() <= 12 ? hex : hex.substring(0, 8) + "…" + hex.substring(hex.length() - 4);
    }

    static String money(Long minor, String currency) {
        if (minor == null) {
            return "an unrecorded amount";
        }
        String cur = currency == null ? "" : currency.toUpperCase(Locale.ROOT);
        int digits = 2;
        try {
            digits = Math.max(0, java.util.Currency.getInstance(cur).getDefaultFractionDigits());
        } catch (IllegalArgumentException | NullPointerException e) {
            // Unknown code: Stripe's minor units are hundredths for almost every currency.
        }
        java.math.BigDecimal amount = java.math.BigDecimal.valueOf(minor, digits);
        return (cur + " " + amount.toPlainString()).trim();
    }
}
