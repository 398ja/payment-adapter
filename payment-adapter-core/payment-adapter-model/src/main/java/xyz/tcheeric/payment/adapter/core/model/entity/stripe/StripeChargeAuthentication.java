package xyz.tcheeric.payment.adapter.core.model.entity.stripe;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * How a card payment was authenticated (payment-adapter#352, V29), from {@code charge.succeeded}.
 *
 * <p>An {@code authenticated} 3D Secure result moves fraud-dispute liability to the card issuer;
 * anything else leaves it with the stall. Keyed by PaymentIntent rather than hung off
 * {@link StripePurchase}, because Stripe does not order events and the charge usually arrives before
 * the session that creates the purchase row.
 */
@Data
@NoArgsConstructor
@Entity
@Table(name = "stripe_charge_authentication")
public class StripeChargeAuthentication {

    /** The one result that shifts fraud liability to the issuer. */
    public static final String AUTHENTICATED = "authenticated";

    @Id
    @Column(name = "payment_intent_id", length = 255)
    private String paymentIntentId;

    @Column(name = "charge_id", nullable = false, length = 255)
    private String chargeId;

    @Column(name = "connected_account_id", length = 255)
    private String connectedAccountId;

    /** Stripe's {@code three_d_secure.result}, or null when no 3DS ran. */
    @Column(name = "three_d_secure_result", length = 32)
    private String threeDSecureResult;

    @Column(name = "three_d_secure_version", length = 16)
    private String threeDSecureVersion;

    /** {@code frictionless} or {@code challenge}. */
    @Column(name = "authentication_flow", length = 16)
    private String authenticationFlow;

    /** {@code payment_method_details.card.brand}, e.g. {@code visa} (V31, #353). */
    @Column(name = "card_brand", length = 32)
    private String cardBrand;

    /** The card's last four digits (V31, #353). */
    @Column(name = "card_last4", length = 4)
    private String cardLast4;

    @Column(name = "livemode", nullable = false)
    private boolean livemode;

    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt;

    /** True only when the issuer authenticated the cardholder, so it carries fraud liability. */
    public boolean isLiabilityShifted() {
        return AUTHENTICATED.equals(threeDSecureResult);
    }
}
