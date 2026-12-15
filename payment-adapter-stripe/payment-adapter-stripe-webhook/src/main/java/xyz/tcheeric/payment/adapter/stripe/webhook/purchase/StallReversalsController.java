package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;
import xyz.tcheeric.payment.adapter.core.model.repository.StripePurchaseRepository;
import xyz.tcheeric.payment.adapter.stripe.webhook.gifting.Nip98Verifier;

/**
 * A stall's card reversals on issued vouchers (imani-wallet#817): what refunds and disputes took
 * back from sales that had already become vouchers. A reversal after the stall redeemed the voucher
 * is the stall's loss (gateway {@code CardBackingGuard}); this service does not know redemptions,
 * so the wallet marks which entries came after one from its own records.
 *
 * <p>{@code GET /api/v1/purchase-state/stall/{stallPubkey}/reversals[?from=&to=]}, read-only, two
 * readers: the stall with NIP-98 signed by that stall key for this exact URL (query included), or
 * the support console with {@code purchase.state.console-token} (ADR 0021). Nothing else: not the
 * issuer's, operator's or gateway read token.
 *
 * <p>{@code amount_minor} is paid - backed, the #365 logic: the refunded amount plus what an open or
 * lost dispute holds. A won dispute counts only its refund. Fiat minor units, no Stripe id, ref,
 * account, buyer or gift data.
 */
@RestController
public class StallReversalsController {

    public static final String PATH = PurchaseStateController.PREFIX + "/stall/{stallPubkey}/reversals";
    static final int MAX_ENTRIES = 200;
    static final Instant FAR_FUTURE = Instant.parse("9999-12-31T00:00:00Z");
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");

    private final StripePurchaseRepository purchases;
    private final Nip98Verifier nip98;
    private final List<String> publicOrigins;
    private final byte[] consoleToken;

    @Autowired
    public StallReversalsController(StripePurchaseRepository purchases,
            @Value("${purchase.state.public-origins:}") List<String> publicOrigins,
            @Value("${purchase.state.read-token:}") String readToken,
            @Value("${purchase.api.token:}") String issuerToken,
            @Value("${purchase.operator.token:}") String operatorToken,
            @Value("${purchase.state.console-token:}") String consoleToken) {
        this(purchases, new Nip98Verifier(), publicOrigins,
                new PurchaseStateController.Credentials(readToken, consoleToken, issuerToken, operatorToken));
    }

    public StallReversalsController(StripePurchaseRepository purchases, Nip98Verifier nip98,
            List<String> publicOrigins, PurchaseStateController.Credentials credentials) {
        this.purchases = purchases;
        this.nip98 = nip98;
        this.publicOrigins = publicOrigins == null ? List.of()
                : publicOrigins.stream().map(String::trim).filter(o -> !o.isEmpty())
                        .map(o -> o.replaceAll("/+$", "")).toList();
        this.consoleToken = usableConsoleToken(credentials);
    }

    /** The console token, unless unset or shared with a writer or the gateway (then no console reads). */
    private static byte[] usableConsoleToken(PurchaseStateController.Credentials c) {
        String console = c.console();
        if (console == null || console.isBlank()
                || console.equals(c.issuer()) || console.equals(c.operator()) || console.equals(c.read())) {
            return null;
        }
        return console.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * @return 200 report, 400 malformed pubkey or date, 401 no or bad credential, 403 signed by
     *         another key, 503 neither NIP-98 origins nor a console token configured
     */
    @GetMapping(PATH)
    public ResponseEntity<?> reversals(@PathVariable String stallPubkey,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        String stall = stallPubkey == null ? "" : stallPubkey.toLowerCase(Locale.ROOT);
        if (!HEX64.matcher(stall).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "stall pubkey must be 64 hex characters"));
        }
        if (publicOrigins.isEmpty() && consoleToken == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "stall reversals are not configured"));
        }
        if (!bearerMatches(consoleToken, authorization)) {
            Optional<String> signer = signerFor(authorization, pathAndQuery(stallPubkey, from, to));
            if (signer.isEmpty()) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "authorization required"));
            }
            if (!signer.get().equalsIgnoreCase(stall)) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "signed by another key"));
            }
        }
        Instant fromAt;
        Instant toAt;
        try {
            fromAt = instant(from);
            toAt = endOf(to);
        } catch (DateTimeParseException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "from and to must be ISO-8601 dates or instants"));
        }
        Instant lo = fromAt == null ? Instant.EPOCH : fromAt;
        Instant hi = toAt == null ? FAR_FUTURE : toAt;
        // Totals cover every reversal in the period. Only the entry list is capped, and says so.
        List<Reversal> all = purchases.findReversedByStall(stall, lo, hi)
                .stream()
                .map(Reversal::of)
                .flatMap(Optional::stream)
                .filter(r -> r.reversed_at() != null && !r.reversed_at().isBefore(lo) && r.reversed_at().isBefore(hi))
                .sorted(Comparator.comparing(Reversal::reversed_at, Comparator.reverseOrder()))
                .toList();
        return ResponseEntity.ok(Report.of(stall, all, MAX_ENTRIES));
    }

    private static String pathAndQuery(String stallPubkey, String from, String to) {
        String path = PurchaseStateController.PREFIX + "/stall/" + stallPubkey + "/reversals";
        List<String> query = new ArrayList<>();
        if (from != null) query.add("from=" + from);
        if (to != null) query.add("to=" + to);
        return query.isEmpty() ? path : path + "?" + String.join("&", query);
    }

    /** Exclusive end: a date means through the end of that UTC day (the console sends dates), an instant is as given. */
    static Instant endOf(String value) {
        Instant at = instant(value);
        return at != null && value.length() == 10 ? at.plus(java.time.Duration.ofDays(1)) : at;
    }

    /** A date is its start of day in UTC. Null for absent. */
    static Instant instant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.length() == 10 ? LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant()
                : Instant.parse(value);
    }

    private Optional<String> signerFor(String authorization, String pathAndQuery) {
        for (String origin : publicOrigins) {
            Optional<String> signer = nip98.verify(authorization, origin + pathAndQuery, "GET", null);
            if (signer.isPresent()) {
                return signer;
            }
        }
        return Optional.empty();
    }

    private static boolean bearerMatches(byte[] expected, String authorization) {
        if (expected == null || authorization == null || !authorization.startsWith("Bearer ")) {
            return false;
        }
        return MessageDigest.isEqual(expected,
                authorization.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * One reversal on an issued voucher.
     *
     * @param amount_minor what the reversal took back: paid - backed (#365)
     * @param reason {@code dispute} while the purchase carries a dispute, else {@code refund}
     * @param dispute_status the dispute's state ({@code OPEN}, {@code WON}, {@code LOST}), null for a refund
     */
    public record Reversal(String voucher_id, long paid_minor, long amount_minor, String currency, String reason,
                           String dispute_status, Instant reversed_at) {

        static Optional<Reversal> of(StripePurchase p) {
            PurchaseStateController.PurchaseState s = PurchaseStateController.PurchaseState.of(p);
            long paid = s.paid_minor() == null ? 0 : s.paid_minor();
            long amount = paid - s.backed_minor();
            if (amount <= 0) {
                return Optional.empty();
            }
            return Optional.of(new Reversal(s.voucher_id(), paid, amount, s.currency(),
                    s.disputed() ? "dispute" : "refund", s.dispute_status(), s.reversed_at()));
        }
    }

    /** One currency's total. */
    public record Total(String currency, long amount_minor, int count) {
    }

    /**
     * @param totals over every reversal in the period, never only the listed entries
     * @param entries newest first, at most {@link #MAX_ENTRIES}
     * @param truncated true when more reversals exist than {@code entries} lists (narrow the period to see them)
     */
    public record Report(String stall_pubkey, List<Total> totals, List<Reversal> entries, boolean truncated) {
        static Report of(String stall, List<Reversal> all, int max) {
            Map<String, long[]> sums = new LinkedHashMap<>();
            for (Reversal r : all) {
                long[] sum = sums.computeIfAbsent(String.valueOf(r.currency()), k -> new long[2]);
                sum[0] += r.amount_minor();
                sum[1]++;
            }
            List<Total> totals = sums.entrySet().stream()
                    .map(e -> new Total(e.getKey(), e.getValue()[0], (int) e.getValue()[1])).toList();
            return new Report(stall, totals, all.stream().limit(max).toList(), all.size() > max);
        }
    }
}
