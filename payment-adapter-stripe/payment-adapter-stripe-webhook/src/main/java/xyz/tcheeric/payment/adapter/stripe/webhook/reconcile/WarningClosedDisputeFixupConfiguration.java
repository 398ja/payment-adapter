package xyz.tcheeric.payment.adapter.stripe.webhook.reconcile;

import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.gateway.config.StripeGatewayProperties;
import xyz.tcheeric.payment.adapter.stripe.webhook.spi.StripePurchaseListener;

/**
 * Runs {@link WarningClosedDisputeFixup} once at start-up, only when
 * {@code purchase.dispute-fixup-364.mode} is set: {@code dry-run} reports, {@code apply} restores.
 * Unset (the default) creates no bean. Run dry first, read the WARN report, then apply.
 */
@Configuration
@ConditionalOnProperty(prefix = "purchase.dispute-fixup-364", name = "mode")
public class WarningClosedDisputeFixupConfiguration {

    @Bean
    ApplicationRunner warningClosedDisputeFixupRunner(StripePurchaseRepository purchases,
            StripeGatewayProperties properties, StripePurchaseListener listener,
            @Value("${purchase.dispute-fixup-364.mode}") String mode) {
        WarningClosedDisputeFixup fixup = new WarningClosedDisputeFixup(purchases,
                new StripeSdkDisputeStatusSource(properties), listener);
        WarningClosedDisputeFixup.Mode parsed = parseMode(mode);
        return args -> fixup.run(parsed);
    }

    static WarningClosedDisputeFixup.Mode parseMode(String mode) {
        return switch (mode.trim().toLowerCase(Locale.ROOT)) {
            case "apply" -> WarningClosedDisputeFixup.Mode.APPLY;
            case "dry-run", "dry_run", "dryrun" -> WarningClosedDisputeFixup.Mode.DRY_RUN;
            default -> throw new IllegalArgumentException(
                    "purchase.dispute-fixup-364.mode must be dry-run or apply, not '" + mode + "'");
        };
    }
}
