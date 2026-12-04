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

    public DisputeEvidenceService(ConnectedStripeAccountRepository accounts, StripePurchaseRepository purchases,
            StripeChargeAuthenticationRepository authentications, Clock clock) {
        this.accounts = accounts;
        this.purchases = purchases;
        this.authentications = authentications;
        this.clock = clock;
    }

    /**
     * @param merchantPubkey the authenticated stall, never taken from the request body
     * @param reference      the purchase's {@code pi_…}
     * @return empty when the stall has no account, or the purchase is not one of its own: the caller
     *         answers 404 either way, so another stall's purchase is indistinguishable from none
     */
    public Optional<DisputeEvidencePack> prepare(String merchantPubkey, String reference) {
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
                        : authentications.findById(reference).orElse(null)));
    }

    DisputeEvidencePack assemble(StripePurchase p, StripeChargeAuthentication auth) {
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

        text.put(Field.RECEIPT, receipt(p, auth, money, gaps));
        text.put(Field.ACCESS_ACTIVITY_LOG, activity(p, gaps));

        text.put(Field.REFUND_POLICY, "Refunds are made when the voucher is returned unspent, so the value cannot be"
                + " both kept and refunded."
                + (p.getRefundedAmountMinor() != null && p.getRefundedAmountMinor() > 0
                        ? " A refund of " + money(p.getRefundedAmountMinor(), p.getCurrency()) + " has been made."
                        : " No refund is recorded for this payment."));
        gaps.add("Attach the voucher terms the buyer saw at checkout (refund_policy_disclosure): Imani does not yet"
                + " keep a copy of the terms in force at the time of sale.");

        if (p.getBuyerEmail() != null) {
            text.put(Field.CUSTOMER_EMAIL_ADDRESS, p.getBuyerEmail());
        } else if (p.getScrubbedAt() != null) {
            gaps.add("The buyer's email was deleted on " + DAY.format(p.getScrubbedAt())
                    + " under Imani's data retention; use the email on the payment in your Stripe dashboard.");
        }

        text.put(Field.UNCATEGORIZED_TEXT, timeline(p, auth));
        gaps.add("Redemption detail at the mint (when and where the voucher was spent) is not held by the payment"
                + " service; add it from your own records if the buyer used the voucher with you.");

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
                due, due != null && !now.isBefore(due), sections, plainText(p, due, sections, gaps), gaps);
    }

    /** The strongest evidence for the reason first (#353). */
    static List<Field> order(String reason) {
        String r = reason == null ? "" : reason;
        return switch (r) {
            case "fraudulent" -> List.of(Field.RECEIPT, Field.ACCESS_ACTIVITY_LOG, Field.CUSTOMER_EMAIL_ADDRESS,
                    Field.PRODUCT_DESCRIPTION, Field.SERVICE_DATE, Field.REFUND_POLICY, Field.UNCATEGORIZED_TEXT);
            case "product_not_received" -> List.of(Field.ACCESS_ACTIVITY_LOG, Field.SERVICE_DATE,
                    Field.PRODUCT_DESCRIPTION, Field.RECEIPT, Field.REFUND_POLICY, Field.CUSTOMER_EMAIL_ADDRESS,
                    Field.UNCATEGORIZED_TEXT);
            default -> List.of(Field.PRODUCT_DESCRIPTION, Field.RECEIPT, Field.REFUND_POLICY, Field.SERVICE_DATE,
                    Field.ACCESS_ACTIVITY_LOG, Field.CUSTOMER_EMAIL_ADDRESS, Field.UNCATEGORIZED_TEXT);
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
            lines.add("voucher " + p.getVoucherId() + " issued");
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
