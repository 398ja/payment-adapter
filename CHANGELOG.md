# Changelog

## [Unreleased]

### Added

- Shop-signed card issuance records, payment side (imani-wallet#834, custody K4). The session's
  `imani_sale` is recorded on the purchase (V35) and handed to purchase-issuer as `sale`. With
  `purchase.shop-record.enabled=true` (default false; needs `stripe.pi-sale-metadata=true` or the
  boot refuses) every card checkout carries a sale nonce, the till's own or a fresh random one.
  `POST /api/v1/purchases/{eventId}/refund` (purchase API token, only with
  `purchase.shop-record.refund-enabled=true`, default false) refunds in full, on the stall's
  connected account and once per purchase, a purchase the stall never signed a record for. It
  never refunds a purchase with a coupon or a mint in flight.

- Refund and dispute notices (imani-wallet#816, #361 finding 2). On a refund (full or partial), a
  dispute opened, won or lost, the stall and the voucher's holder each get a NIP-17 DM
  (`imani-card-payment-notice/1`) sealed by `purchase.gateway.private-key` and handed to
  gateway-customer's event index, where the wallet's DM poll reads. Fiat minor units and the
  voucher id only, no Stripe ids. Sent once per change of state, so Stripe redeliveries and the
  #368 re-check send nothing more. Off until `purchase.notify.index-url` (gateway-customer base
  URL, env `PURCHASE_NOTIFY_INDEX_URL`) is set.

### Changed

- Code gifts only for shops whose key S Imani does not hold (imani-deploy#639, Eric 2026-12-14).
  A code gift is sold only when the stall's signed `online_shop.platform` names a self-hosted plugin
  (woocommerce, wordpress, magento, prestashop), the shop is not on `*.myshopify.com`, and
  imani-checkout-shopify answers `{"held": false}` at `GET /internal/v1/shop-keys/{S}`
  (`purchase.gifting.shopify-keys-url` and `-token`; `none` only where no imani-checkout-shopify registry runs). Shopify, an unknown platform, a held key or an
  unreachable lookup is refused (409 SHOP_UNAVAILABLE). Support note: a code-gift draft created for
  such a shop before this release now fails at pay with 409 SHOP_CHANGED. Nothing was charged, and
  the buyer can start again with a voucher.

### Fixed

- `GET /api/v1/purchase-state/holder/{ref}` is no longer readable by anyone who saw the voucher
  token: a read is NIP-98 signed by the purchase's recipient key (`recipient_pubkey`), for that URL
  and `GET`. Another signer, a purchase with no recipient key, an unknown ref and a malformed ref
  all read 404. Unsigned reads are still answered, with `Deprecation` and `Sunset` headers, until
  `purchase.state.holder.legacy-until` (env `PURCHASE_STATE_HOLDER_LEGACY_UNTIL`, default
  `2027-01-31T00:00:00Z`, empty closes it now), then 401 (#366). An exact replay of a signed read
  is a 401: answered event ids are kept in a bounded in-memory cache (120 s TTL, 100,000 ids), the
  same rule as the other NIP-98 routes. **After 2027-01-31 a claim-link voucher loses its card
  badge:** that purchase has no recipient key, so no signer can read it, and the badge shows
  "unknown". The gateway still refuses a refunded voucher at redeem.
- A partial dispute no longer freezes the whole card voucher: `backed_minor` is now
  paid - refunded - disputed (open or lost), stored in the new `disputed_amount_minor` column (V33).
  Rows disputed before V33 still hold the whole purchase. The stall's purchase list carries
  `backed_minor` too (#365).
- A Stripe dispute closed as `warning_closed` now restores the voucher's backing instead of freezing
  it forever. Every close status is mapped explicitly in `DisputeClosure.ofStripeStatus`; unknown
  statuses keep the block, log at WARN and count `stripe_dispute_unknown_status_total`. The listener
  SPI `onPurchaseDisputeClosed` now takes Stripe's raw status. One-off fix-up
  `purchase.dispute-fixup-364.mode=dry-run|apply` re-evaluates existing rows (#364).

### Changed

- Upgraded nostr-java from 1.2.1 to 2.4.4 (major). Migrated to the 2.x module layout:
  `nostr-java-api` dropped, `nostr-java-crypto`/`nostr-java-encryption` replaced by
  `nostr-java-core`, `nostr-java-id` replaced by `nostr-java-identity`.
- Replaced removed `ElementAttribute` tag API with `GenericTag.of(...)` / `GenericTag#getParams()`
  in `CashInvoiceEvent` and `CashEventSubscriber`.

### Added

- **Reversal re-check for missed Stripe webhooks** (#362). Every 6 h, delivered card purchases inside
  the 120-day dispute window are re-read from Stripe and any refund or dispute their webhook never
  delivered is applied through the webhook's own listener transitions, idempotently. New metrics
  `imani_stripe_reversal_drift_total`, `imani_stripe_reversal_rechecks_total`,
  `imani_stripe_reversal_recheck_last_completed_seconds` and
  `imani_payment_webhook_last_verified_seconds`.
- **Readiness on the Stripe webhook subscription** (#362). The `stripeWebhookSubscription` health
  contributor fails readiness in prod when an endpoint is unconfigured, disabled or missing a handled
  event; `stripe.webhook.subscription-check.enforcement=WARN` keeps it informational elsewhere.

- **PayPal instalment plans, mirroring Stripe's** ([ADR 0003](docs/adr/0003-paypal-instalment-plans.md)).
  `POST /api/v1/checkout/paypal/plan` (Stripe's plan body, refusals, codes and response) creates a product,
  billing plan (`total_cycles` = the fixed term) and subscription on the stall's own PayPal account and returns
  PayPal's approval page. Each `PAYMENT.SALE.COMPLETED` issues one instalment of vouchers through the shared ledger;
  `BILLING.SUBSCRIPTION.*` events move the plan; sale refunds and reversals reverse the row and mark the plan
  `ATTENTION`. `recurring_plan` gains a `processor` column (V30); the shared plan cancel route hands PayPal plans to
  a new `ProcessorPlanCanceller`; a PayPal instalment reconciler recovers lost sales, lost activations and abandoned
  approvals. PayPal disconnect is refused while plans charge (`ACTIVE_PLANS`) and a revoked consent orphans them.
  Off unless `paypal.recurring.enabled=true`. Not yet run against PayPal (account KYC pending; third-party
  subscriptions need PayPal to enable them for the partner app).
- **Support console purchase read** (ticket 68, ADR 0021). `purchase.state.console-token`
  (`PURCHASE_STATE_CONSOLE_TOKEN`) reads `GET /api/v1/purchase-state/ref/{ref}` and the new
  `GET /api/v1/purchase-state/voucher/{voucherId}`, answering the existing `PurchaseState`. Unset,
  or equal to the issuer, operator or gateway read token, refuses every console call (503).
  Constant-time compare. PayPal capture ids resolve through `/ref`.
- **PayPal card payments, mirroring Stripe** ([ADR 0002](docs/adr/0002-paypal-card-purchases-mirror-stripe.md)).
  A stall onboards its own PayPal seller account (`/api/v1/paypal/connect/accounts`, Partner
  Referrals) and a buyer pays it on PayPal's card form (`POST /api/v1/checkout/paypal/purchase`,
  Stripe's body, refusals and response). Orders are created as the seller with the stall as payee,
  captured on `CHECKOUT.ORDER.APPROVED`, on the buyer's return
  (`GET /api/v1/checkout/paypal/return`) or by the new PayPal reconciler, always with one
  `PayPal-Request-Id`. Paid purchases, refunds and disputes land in the same `stripe_purchase`
  ledger (new `processor` column, V23) through the same listener, so the Purchase Issuer serves
  them unchanged. Webhooks at `/webhook/paypal` and `/api/v1/paypal/connect/webhooks` are verified
  locally against PayPal's certificate. Reference verification at
  `/api/v1/paypal/connect/accounts/{pk}/payments/{capture}/verification`. Off unless
  `PAYPAL_ENABLED=true`; see [configuration](docs/reference/configuration.md). Stripe's stale and
  parked sweeps now read only Stripe rows, and the operator's live check is routed by processor.
- **Card payments are Essentials and above.** purchase-issuer's readiness now answers
  `card_payments_not_in_plan` for a stall with no paid plan. The checkout
  (`POST /api/v1/checkout/purchase`) and the gifting site's pay step already refused every
  not-ready stall before Stripe; this names the reason for the buyer: 409 with "This merchant
  doesn't take card payments on their current plan. Nothing was charged." and
  `reason: card_payments_not_in_plan` (`StallReadinessClient.NOT_IN_PLAN`), counted as
  `imani_payments_total{status="refused",reason="not_in_plan"}` (new `Reason.NOT_IN_PLAN`), apart
  from enrolment's `not_ready`. No configuration change.

## [0.32.0] - 2026-11-20

### Added

- **A failed card payment says why.** `payment_intent.payment_failed` now reads Stripe's
  `last_payment_error` (`decline_code`, else `code`) and maps it to a fixed `reason` on
  `imani_payments_total{source="card",status="failed"}`: `card_declined`, `insufficient_funds`,
  `expired_card`, `incorrect_cvc`, `authentication_required`, `fraudulent`, `processing_error`,
  anything else `other`. Before, every failure was `card_declined`. A failure with no detail
  (`checkout.session.async_payment_failed`) stays `card_declined`. The raw code, `pi_` and
  customer never become labels. Still counted once per event, never on Stripe retries.

## [0.31.0] - 2026-11-19

### Security

- **`xyz.tcheeric` logs at INFO by default in every profile** (#287). The shipped
  `logback-spring.xml` (and the webhook and client `logback.xml`) set it to DEBUG, prod included,
  which logs request and payload detail. DEBUG is now opt-in per environment with
  `LOGGING_LEVEL_XYZ_TCHEERIC=DEBUG`. No test relies on DEBUG from these files (the one test that
  needs DEBUG sets the level itself).

## [0.30.0] - 2026-11-19

### Added

- **A stall can list its own card sales** (imani-wallet#275, card atomicity U9, the pull on
  login). New read-only `GET /api/v1/purchases?stall=<pubkey>`: purchases for that stall that minted
  a coupon, newest first, at most 200, each with `voucher_id`, `ref` (the `pi_`), `amount_minor`,
  `currency`, `livemode`, `status` (the row's state), `payment` (`PAID` | `PARTLY_REFUNDED` |
  `REFUNDED` | `DISPUTED`) and `paid_at` (when the webhook recorded the payment, the independent
  sale time the wallet checks a sale record against). Two callers: the stall, NIP-98 signed by that
  stall key for `GET <origin>/api/v1/purchases?stall=<pubkey>` (origins from
  `PURCHASE_STATE_PUBLIC_ORIGINS`, another key 403), and the purchase issuer with
  `PURCHASE_API_TOKEN`. `PurchaseApiTokenFilter` lets exactly that GET with a `Nostr` header
  through without the token; every other route under the prefix still needs it. No account,
  session, buyer, recipient or gift data. No migration.
  **Consumers:** the edge must route `GET /api/v1/purchases` (that exact path, nothing under it) to
  this service for the wallet origin; imani-wallet#275 calls it on login.

- **Refund and dispute state is readable, with its own credentials** (imani-wallet#277,
  payment-adapter#265). New read-only `GET /api/v1/purchase-state/stall/{stallPubkey}` (NIP-98
  signed by that stall key for `GET <origin>/api/v1/purchase-state/stall/{stallPubkey}`, origins
  from `PURCHASE_STATE_PUBLIC_ORIGINS`, comma separated) and `GET /api/v1/purchase-state/ref/{pi_}`
  (`Authorization: Bearer $PURCHASE_STATE_READ_TOKEN`, for the gateway's redeem guard). Each answers
  `voucher_id`, `ref`, `paid_minor`, `currency`, `refunded_amount_minor`, `disputed`,
  `dispute_status`, `reversed_at`, `backed_minor` (paid - refunded, 0 while disputed) and `status`
  (`PAID` | `PARTLY_REFUNDED` | `REFUNDED` | `DISPUTED`). Outside `/api/v1/purchases`, so
  `PURCHASE_API_TOKEN` reads neither, and a read token that is unset or equal to the issuer's or
  operator's token refuses every call (503). No Stripe account, session or buyer data in the answer.
  Plus `GET /api/v1/purchase-state/holder/{pi_}` for a voucher's holder: status and amounts only
  (no voucher id, stall or account), unauthenticated because the `pi_` inside the signed voucher is
  the capability, rate limited per address (30 burst, 1 per 2 s), 404 alike for unknown and malformed.
- **`charge.dispute.closed` is handled** for card purchases: `status=won` clears `disputed` (the
  voucher is spendable again), anything else records it as lost. Migration V22 adds
  `stripe_purchase.dispute_status` (OPEN | WON | LOST) and an index on `stall_pubkey`.
  **Consumers:** the Connect payments endpoint must subscribe to `charge.dispute.closed`; the
  subscription check now requires it.
- **Gift data retention (imani-wallet#570).** `POST /api/v1/purchases/{eventId}/scrub?all=true`
  now also nulls the purchase's Purchase Draft personal fields (`buyer_email`, `recipient_email`,
  `message`, `sender_name`, `sealed_secret`), and answers 503 on a concurrent write so the issuer
  retries. A new hourly job (`GiftDataRetention`, `purchase.retention.interval-ms`) does three
  things: drafts never paid for and past `expires_at` by `purchase.retention.abandoned-draft-days`
  (default 30) lose their personal fields; gift purchases still holding them
  `purchase.retention.backstop-days` (default 400) after the claim window (vouchers) or the code's
  expiry (codes) are scrubbed with their draft and logged as a warning (event id only); and paid
  drafts whose purchase was already scrubbed lose their copy (so the first run is the backfill of
  existing rows). Amount, currency, stall, timestamps and Stripe ids are kept. No migration.
  **Consumers:** purchase-issuer with imani-wallet#570 calls `scrub?all=true` when a gift is done.

### Fixed

- **A paid Checkout Session no payment-adapter created is parked, not owed** (staging 2026-11-12,
  CardPaidNotIssued for 44 h). A Connect webhook reports every payment on a stall's connected
  account, and an untagged session (no `imani_env`: a Stripe dashboard payment link, the Stripe CLI,
  a deployment that does not stamp) was recorded `OWED` with none of the pre-charge checks having
  run, the stall's card-sales readiness (#293) above all. One such session on a newly onboarded
  stall with no enrolled issuer was refused by purchase-issuer every 15 s for 44 h. When
  `STRIPE_ENVIRONMENT` is set, an untagged paid session is now recorded `NEEDS_ATTENTION` with the
  new reason `unstamped_session`: never dropped, never claimed, counted by
  `imani_payments_paid_unissued` and `imani_payments_card_needs_attention{reason="unstamped_session"}`
  (pre-registered at 0). Refund it, then `retry` (it goes `REFUNDED`), or `retry` once the stall can
  issue (it goes `OWED`). Applies to the reconciler's lost-purchase recording too, which goes
  through the same listener. A deployment with `STRIPE_ENVIRONMENT` unset behaves as before. No
  migration (`attention_reason` is `VARCHAR(32)`). **Consumers:** none must act. The
  `CardPurchaseNeedsAttention` rules match reasons negatively, so they cover the new one;
  imani-deploy's runbook lists it.

## [0.29.0] - 2026-11-06

### Added

- **Gift business metrics** (business-metrics contract, 2026-11-05).
  `imani_product_items` and `imani_product_value` with `product="gift"` and labels
  `state` (outstanding|redeemed|returned|expired|cancelled), `unit` (upper-case currency, 40 then
  `OTHER`), `kind` (voucher|code) and `delivery` (email|handle), re-derived every 60 s
  (`business-metrics.poll-interval`) by one grouped read-only query over `stripe_purchase`, plus
  `imani_business_metrics_poll_failures_total{source="payment-adapter"}` and
  `imani_business_metrics_last_poll_seconds{source="payment-adapter"}`. payment-adapter owns every
  gift state: the purchase issuer reports what the recipient did to the new
  `POST /api/v1/purchases/gifts/{draftId}/outcome` (PARTLY_USED | CLAIMED | EXPIRED | RETURNED,
  purchase API token, idempotent, a final outcome never moves back). Migration V21 adds
  `gift_outcome`, `gift_remaining_minor`, `gift_outcome_at` and indexes on `delivery_kind` and
  `draft_id`. Value is major units of the face currency.

## [0.28.1] - 2026-11-05

### Fixed

- **Email and shop-code gifts are discharged** (#316, imani-wallet#410 G14). These gifts have no
  recipient key and no DM, so they were never registered, and gateway-core's verdict could never
  say "fulfilled". The purchase stayed ISSUED and CardPaidNotIssued fired for ever. A locked gift is
  now registered to pay R (the buyer's refund key). On an unpaid verdict, payment-adapter asks
  gateway-core to record the row's OWN coupon as a locked gift, then asks for the verdict again and
  runs every existing check. The issuer's word is never taken. Wallet purchases and handle gifts are
  unchanged. A stuck gift discharges on the next re-check sweep. Needs imani-gateway-core 0.36.2;
  against an older core, a gift stays unverifiable, not refused.

## [0.28.0] - 2026-11-05

### Added

- **Shop-code gifts** (imani-wallet#410, #314). A purchase draft may ask for `gift: "code"`: a
  checkout code for the stall's online shop instead of a voucher. Accepted only with
  `purchase.gifting.code-gifts=true` (default off), only for email delivery, and only for a stall
  whose newest signed `imani:merchant` record has a valid `online_shop`. The draft pins the shop key,
  the shop url and the code's expiry (migration V20), refuses a refund key that is the buyer's, the
  shop's or the stall's, mails every code buyer the `gift-code-return-link` (no take-back), and pay
  answers `409 SHOP_CHANGED` when the shop went away or changed its key since review.

## [0.27.0] - 2026-11-03

### Fixed

- **A paid Checkout Session another deployment created is no longer recorded as a debt** (#308).
  New `stripe.environment` (`STRIPE_ENVIRONMENT`, e.g. `staging`, `dev`) is stamped on every
  purchase session as `imani_env`. The webhook listener and the reconciler skip a paid session whose
  `imani_env` names a different deployment (logged `purchase_foreign_environment`, no Stripe read
  in the reconciler). Untagged sessions are still recorded, and with no `STRIPE_ENVIRONMENT` nothing
  changes. Staging, 2026-10-28/29: a developer's local gifting site on staging's test key charged a
  stall 55 times, and staging recorded GBP 315 of debts it never sold (`CardPaidNotIssued`).

## [0.26.0] - 2026-10-29

A **minor** with a breaking default: the gifting Purchase Draft API (#305, imani-wallet#410), NAP
cookie login for gift buyers, the return link emailed at Pay (G15) and the G17 claim window.
`purchase.gifting.kinds` now defaults to empty, so set it (e.g. `handle,email`) to sell gifts, and
set `purchase.gifting.mailer-url`, `mailer-token` and `wallet-origin` for guest handle/email Pay.

### Added

- Gifting Purchase Draft API and one Checkout Session per draft (imani-wallet#410); a signed-in stall
  cannot buy gifts. G17: claim-by = min(half the stall's validity, 14 days), and the return-link
  email says the spend-by date.
- Gifting (imani-wallet#410 G15): a guest handle/email gift's Pay (`POST /api/v1/checkout/purchase`
  `{draftId, returnLink}`) checks the return link against the draft's refund key and emails it via
  imani-mailer (`gift-return-link`) before the first Checkout Session. New config
  `purchase.gifting.mailer-url`, `mailer-token`, `wallet-origin`; unset refuses guest handle/email Pay (503).
- Gifting NAP login (`/api/v1/gifting/auth/{init,complete,session,logout}`, nap-server 0.9.0): customers
  only, HttpOnly SameSite=Lax cookie `imani_gifting_session` on `/api/v1/gifting` (30 min idle, 2 h
  absolute), so a signed-in buyer survives the trip to Stripe. Drafts accept the cookie or NIP-98.

### Changed

- Gifting: the sender's email is required on every gifting draft, signed in or not, and stored for
  signed-in buyers too.

### Removed

- Gifting "to myself": a `self` draft is refused (422 "Choose who the gift is for."), and
  `purchase.gifting.kinds` now defaults to empty (nothing sellable until configured). Wallet Buy-page
  purchases are unchanged.

## [0.25.0] - 2026-10-23

Gateway key rollover without a drain (#288). No migrations. With the new variables unset, behaviour
is unchanged.

### Added

- **Gateway key rollover without a drain (#288).** `PURCHASE_GATEWAY_PREVIOUS_PUBKEYS` (comma-separated
  x-only hex, PUBLIC keys only) and `PURCHASE_GATEWAY_PREVIOUS_PUBKEYS_UNTIL` (ISO-8601, required with
  any key, at most 21 days ahead). Until then, a purchase whose terms core says a previous key registered
  is this service's own, so rotating `PURCHASE_GATEWAY_PRIVATE_KEY` (a forced rotation after a leak, too)
  no longer strands open purchases or pauses card sales. Boot refuses a malformed or off-curve key, a
  missing or distant end, or the current private key named as a pubkey. The window closes without a
  restart. A previous key only vouches for purchases recorded no later than the boot that adopted the
  rollover, so a leaked old key cannot squat purchases made after the rotation (review of #303).
  Optional `PURCHASE_GATEWAY_PREVIOUS_PUBKEYS_FROM` pins that cutoff to the first rollover boot, so a
  restart inside the window does not widen it. The pin can only narrow the cutoff, never move it
  later than the current boot. No
  gateway-core change: the discharge's GET is not creator-scoped, and an existing binding is
  never re-registered. Runbook: imani-deploy `docs/runbooks/purchase-gateway-key.md`.

### Fixed

- **The registering key is compared x-only (#288, gc#255 F1).** A `02`/`03`-prefixed form of this
  service's own key in core's `creatorPubkey` is no longer refused as somebody else's.
- **A release build no longer pushes `:latest` (#264).** jib pushes only the `${project.version}` tag.
  Promotion to `:latest` stays an explicit operator step.

### Changed

- Dependency bumps: commons-beanutils 1.11.0 (#224), awaitility 4.3.0 (#221, test only).

## [0.24.0] - 2026-10-20

Defence in depth for a missed refund or dispute webhook (#286). No migrations. Set
`STRIPE_WEBHOOK_ENDPOINT_ID` and `STRIPE_CONNECT_WEBHOOK_ENDPOINT_ID` (the endpoints' `we_...` ids,
not secrets) or the subscription check reports itself failed. Alert rules: imani-deploy.

### Fixed

- **An operator `retry` re-reads the payment live from Stripe first (#286 item 3).** Retrying a parked
  (NEEDS_ATTENTION) purchase now reads its PaymentIntent and latest charge (refunds, dispute) on the
  stall's connected account, reusing the reconciler's read (#282). A refund or dispute the row did not
  carry is recorded through the webhook's own listener path (`refunded_amount_minor`, `disputed`,
  `reversed_at`) and the retry is refused with a 409 `{error: retry_refused, reason, detail}`
  (`disputed`, `refunded_after_issue`, `refunded`, `no_payment_intent`). A refund found before issue is
  closed as REFUNDED by a second retry, never minted. Stripe unreachable or disabled fails closed: 503
  `stripe_unavailable`, nothing moves. Before this, a missed `charge.refunded` let a retry return a
  refunded purchase to OWED and mint.
- **A retry is refused inside the resolve too when the row records a dispute, or a refund with a
  coupon (review of #296).** The live read runs outside the transaction, so a webhook landing during
  it could otherwise let the retry through to OWED or ISSUED. 409 like the other refusals.
- **The reconciler reads parked rows live too (#286).** Up to `purchase.reconcile.parked-batch-size`
  (20) NEEDS_ATTENTION rows a run, rotating, so a missed refund or dispute is on the row before an
  operator looks. Facts only; the row stays parked. A read that finds nothing new writes nothing.

### Added

- **Webhook subscription check (#286 item 2).** At startup and every `purchase.reconcile.interval`,
  `GET /v1/webhook_endpoints/{id}` for the payments and Connect endpoints, compared with the event types
  the handlers act on, derived from their registries (`StripePaymentEvent`, `StripeConnectEvent`; the
  handlers now dispatch through them exhaustively). Gauges `imani_stripe_webhook_events_missing{endpoint}`
  and `imani_stripe_webhook_subscription_check_failed{endpoint}`, bound at 0; `[alert]` log naming the
  missing events. Never fatal, never logs a key or signing secret.

### Configuration

- `stripe.webhook-endpoint-id` (`STRIPE_WEBHOOK_ENDPOINT_ID`), `stripe.connect.webhook-endpoint-id`
  (`STRIPE_CONNECT_WEBHOOK_ENDPOINT_ID`), `purchase.reconcile.parked-batch-size` (20).

## [0.23.0] - 2026-10-18

Card checkout asks purchase-issuer whether the stall is ready before taking money (#293, #294). No
migrations. Deploy after imani-wallet 0.31.0's purchase-issuer (its `/ready` reason codes); the
default `PURCHASE_ISSUER_BASE_URL` (`http://purchase-issuer:8791`) is right for a compose network
that has both. Under a `prod`/`production` profile it is empty and checkout fails closed (503)
until it is set.

### Fixed

- **Card checkout refuses a stall purchase-issuer says is not ready (#293, imani-wallet#315 review F1).**
  `POST /api/v1/checkout/purchase` now asks `GET {purchase-issuer}/api/v1/card-sales/ready/<stall>`
  before creating a Checkout Session. Not ready is a 409 `{error, reason}` (`not_enrolled`,
  `validity_never_expires`, `validity_outlives_delegation`, `validity_unknown`); readiness unknown
  (timeout of 2 s, PI down, a bad answer, URL unset) fails closed with a 503. No Stripe call in either
  case, so a direct API call can no longer take money for a coupon the mint will park. Answers are
  cached per stall for 30 s (unknown is never cached). New metric reasons `not_ready` and
  `readiness_unknown`.
  Review of #294: the 2 s deadline now covers the whole answer (a PI that stalled after its headers
  held the checkout with no bound and then let it through), and an ambiguous body (a duplicated
  `ready` key, or a second JSON value) is unknown rather than whichever value wins.

### Configuration

- `purchase.issuer.base-url` (`PURCHASE_ISSUER_BASE_URL`), default `http://purchase-issuer:8791`, but
  empty (fail closed) under a `prod`/`production` profile. Also `purchase.issuer.timeout-ms` (2000)
  and `purchase.issuer.ready-cache-seconds` (30).

## [0.22.0] - 2026-10-16

A card discharge is pinned to the row's own coupon (imani-wallet#287, U4, #290). No migrations, no new
configuration. Deploy after gateway-core 0.28.0 (`voucherIds`); with an older core a discharge reads
UNVERIFIABLE and waits, it is never falsely discharged.

### Fixed

- **A card discharge is pinned to the row's own coupon (imani-wallet#287, U4).** The fulfilment
  verdict now names the coupons gateway-core counted (`voucherIds`, core U1).
  `PurchaseDischargeService.mismatch()` refuses when the row's `voucher_id` (or, before one is
  recorded, the issuer's claimed one) is not among them, so another coupon of the same stall,
  buyer and face can no longer close this debt. An answer without `voucherIds` (a core older
  than U1) is UNVERIFIABLE, not REFUSED, and counts no attempt: the row stays ISSUED and the
  re-check discharges it once core names the coupon.
- **`last_failure` says the voucher was delivered (imani-wallet#289, E4).** When the gateway
  does not (yet) count a discharge, the row reads "voucher … delivered, discharge not yet
  confirmed by the gateway" instead of implying the buyer has nothing. Only the issuer's own
  discharge call says "delivered": the 15-minute re-check also asks about rows whose delivery
  failed, and reads "voucher … issued, the gateway has not yet confirmed its delivery" (U4
  review).
- **A discharged row keeps its own coupon (U4 review).** On DISCHARGED the row stored the
  caller's `voucherId`, so a caller naming another coupon that core also counted replaced the
  row's id. It now stores the pinned one.
- **An older core's wrong answer is still refused (U4 review).** Without `voucherIds`, every
  mismatch (wrong buyer, underpayment, another stall, a squatter's terms) read as UNVERIFIABLE.
  Only the missing coupon list itself is unverifiable now; the other facts are refused as before.

## [0.21.1] - 2026-10-16

Security patch (#285). No migrations, no new configuration.

### Security

- **At DEBUG, startup logged `PURCHASE_GATEWAY_PRIVATE_KEY` in plaintext (found on staging,
  2026-10-16).** `PaymentGatewaySpringApplication.displayAllProperties` dumped every environment
  variable and Spring property, filtered by a substring denylist that knew `privatekey` and
  `private-key` but not the env-var spelling `private_key` (nor `api_key`, `access_key`,
  `secret_key`, `*_NSEC`, `*_MNEMONIC`, credentials inside URLs, ...). The dump is removed outright
  rather than patched: it existed only for debugging. Actuator `env` is not exposed in any profile
  (exposure is `health,info,prometheus,metrics`); if the resolved configuration is ever needed,
  expose it temporarily on the unpublished management port, where values stay masked
  (`management.endpoint.env.show-values` defaults to `never`). `StartupLogSecretLeakTest` boots
  the real `main` in a child JVM at DEBUG with a gateway private key, a Stripe secret key, a jdbc
  URL carrying a password, an nsec and every secret the application binds (purchase API and
  operator tokens, mint and gateway webhook secrets, datasource password, Connect webhook secret)
  in its environment, and asserts none of the values appears in the output.
  `StripeGatewayProperties.secretKey`, `StripeConnectProperties.webhookSecret`,
  `CashInvoice.ephemeralPrivkey`/`proofCode` and `CashIntent.proof` are also excluded from their
  Lombok `toString`. Any deployment that ran at DEBUG has the key in its logs; rotating
  it is the key owner's decision.

## [0.21.0] - 2026-10-16

Card payment atomicity, waves 1-3 (umbrella #270, card atomicity audit 2026-10-15): #275, #279,
#278, #281, #280, #282. **RUNS MIGRATIONS V14-V18** (V14 adds two UNIQUE indexes on
`stripe_purchase`; it fails if duplicate rows already exist, which would be a double-issued payment
for a person to look at first; V15-V18 are additive). New optional configuration
`PURCHASE_OPERATOR_TOKEN`; the Stripe reconciler runs whenever `stripe.enabled`.

### Fixed

- **A webhook left PROCESSING by a crash lost a paid purchase, and one paid session could become two
  debts ([#271](https://github.com/398ja/payment-adapter/issues/271), PR #275, card atomicity audit
  S5b, S1c).** The PROCESSING mark carries `processing_started_at` (migration V15); a mark older than
  2 minutes (or from before V15) is taken over, and a fresh one, or a delivery that loses the race to
  insert it, answers 5xx so Stripe retries instead of being told the event is done. The purchase
  listener looks the Checkout Session up first, and migration V14 makes `checkout_session_id` and
  `payment_intent_id` unique, so a session announced by two events records one debt.
- **Every fulfilment GET/PUT to gateway-core got 401 "Invalid signature" (B2,
  imani-deploy#213/#214, PA#270).** `GatewayFulfilmentClient` signed its NIP-98 event with
  nostr-java's `Identity.sign`, which signs sha256 of its input, so the signature covered
  sha256(id) rather than the event id. It now signs the raw 32-byte NIP-01 id with BIP-340
  (`Schnorr.sign(id, key, auxRand)`), which is what `Nip98AuthFilter` verifies. New
  `GatewayFulfilmentSignatureTest` verifies the GET and PUT headers exactly as the gateways do
  and cross-checks a nostr-tools vector.
- **The purchase API's token guard was skipped by a matrix parameter on an upper segment
  (second review of #280; present since the guard landed in cce2530).** Spring strips `;x=y`
  from every path segment before routing, but the guard matched the prefix on the raw decoded
  path, so `GET /api;x/v1/purchases/owed` or `/api/v1/purchases;a=b/owed` listed every stall's
  debts with **no token**, and `POST /api;a/v1/purchases/{id}/resolve` let the issuer's token (or
  none) resolve. The guard now strips matrix parameters and resolves `.`/`..` segments before it
  classifies. Pinned by `PurchaseApiGuardRoutingTest`, which drives the real Tomcat and router
  over a raw socket.
- **A Stripe outage at card checkout held the buyer ~2 minutes and then answered 400
  ([#274](https://github.com/398ja/payment-adapter/issues/274) PA part, card atomicity audit S9).**
  The Checkout create call is bounded (`stripe.checkout-connect-timeout-ms` 5000,
  `stripe.checkout-read-timeout-ms` 10000, `stripe.checkout-max-network-retries` 1; the retry
  reuses the idempotency key). `POST /api/v1/checkout/purchase` answers **503** with
  `Retry-After: 5` and `{"error":"card payments are briefly unavailable, try again"}` when Stripe
  is unreachable, times out, or answers 5xx/429. Stripe validation refusals keep the 400.
- **A refund or dispute on a card coupon purchase answered 500, and a payment refunded before
  issue was still minted ([#267](https://github.com/398ja/payment-adapter/issues/267), card
  atomicity audit S8, S12).** `charge.refunded` and `charge.dispute.created` carrying an
  `account` (a direct charge on the stall) now go to the purchase listener, are logged and
  answered 2xx, including when the purchase is unknown. The row found by `payment_intent_id`
  records Stripe's cumulative `refunded_amount_minor` (never decreases, so redeliveries are
  no-ops) or `disputed`. A purchase refunded before any coupon exists (OWED, ISSUING, BLOCKED)
  becomes **REFUNDED**: the claim and `/owed` never match it, `/discharge` answers 409 (a voucher
  from a mint already in flight is recorded on the row), and a failure report never moves it
  back to OWED. Refunds of issued coupons are not supported yet (#265): recorded only.
  Migration V16 adds `refunded_amount_minor`, `disputed`, `reversed_at`.
  Purchase refunds and disputes are counted in `imani_payments{source=card,status=refunded|disputed}`
  like the mint path's (#268).

### Added

- **Stripe purchase reconciler ([#272](https://github.com/398ja/payment-adapter/issues/272),
  card atomicity audit U10, S10).** A paid card purchase whose row was lost (DB restore, webhook
  outage past Stripe's retry window) was never re-driven. `StripePurchaseReconciler` (only when
  `stripe.enabled`; `purchase.reconcile.*`, default every 10 min) lists each `charges_enabled`
  connected account's complete Checkout Sessions (`Stripe-Account`, per-account cursor with a 1 h
  overlap, migration V18 `stripe_reconcile_cursor`, a lease per account instead of ShedLock, which
  PA does not have) and records each paid session without a row through the webhook's listener as
  `reconcile:<cs_id>` (the V14 uniques dedupe a racing webhook). **The live PaymentIntent/Charge is
  read first:** a refunded payment is recorded REFUNDED in the same transaction, a disputed one is
  parked `disputed_before_issue`; only an intact one becomes OWED. Stale rows are parked, never
  re-minted (gc#232): ISSUING with a lease lapsed > 1 h -> `stale_issuing`, ISSUED older than 14 d
  -> `stale_issued`, BLOCKED -> `issue_blocked` (or REFUNDED / `disputed_before_issue` per the live
  check; staging purchase #1 lands in `issue_blocked` for an operator `retry`). Bounded: 50 Stripe
  reads per run, a 429 ends the run, an unfinished pass resumes where it stopped. New counter
  `imani_payments_reconciled_total{source="card"}` (pre-registered, never throws). New attention
  reasons `stale_issued`, `issue_blocked`, `disputed_before_issue`. Review fixes: an OWED row is
  re-read at Stripe after its commit (a refund/dispute landing between the read and the commit
  went to a webhook that found no row); a constraint failure is "already recorded" only when a
  row for the session/`pi_` exists, else the cursor is kept; restricted (charges disabled)
  accounts with a cursor stay in scope, least recently reconciled first; the stale sweep has its
  own budget, re-checks staleness on the fresh row, and parks (fail closed) when Stripe will not
  answer. `/resolve retry` of a refunded `gateway_unrecorded` row with no coupon now closes it as
  REFUNDED (#219 review F5: it could never leave NEEDS_ATTENTION).
- **NEEDS_ATTENTION for card purchases ([#273](https://github.com/398ja/payment-adapter/issues/273),
  card atomicity audit U7).** A purchase nothing automatic can safely move on is parked in status
  `NEEDS_ATTENTION` with a reason: `gateway_unrecorded` (gc 409 UNRECORDED, gc#232: mint state
  unknown, never retried), `delivery_exhausted` (for imani-wallet#274) or `stale_issuing` (the
  claim lease lapsed `purchase.claim.max-lease-expiries` times, default 3; the claim parks the
  row instead of handing it out). The claim and `/owed` never match a parked row, and a failure
  report never moves it.
  - `POST /api/v1/purchases/{eventId}/attention` `{reason, detail?, worker?, voucherId?}`, for
    purchase-issuer: 200 parked (idempotent, first reason stands), 400 unknown or derived reason,
    404, 409 closed or held by another worker's live claim, 503 lost an optimistic lock (retry).
  - `POST /api/v1/purchases/{eventId}/resolve` `{action, voucherId?, operator?, note?}`, operator:
    `retry` (back to OWED, or ISSUED when a coupon exists, or REFUNDED when no coupon exists and
    the payment was refunded while parked; refused for `gateway_unrecorded`), `discharged`
    (delivered by hand, names the voucher; 400 if it differs from one the row already records),
    `acknowledge` (a refund or dispute after issue; no status change). 200 (idempotent), 400, 404,
    409, 503. No refund or revoke action (#265).
  - `GET /api/v1/purchases/attention`: parked rows, oldest first.
  - **New configuration `PURCHASE_OPERATOR_TOKEN` (`purchase.operator.token`)**: `/resolve` takes
    ONLY this token, never the issuer's `PURCHASE_API_TOKEN`, so a leaked issuer token cannot close
    a parked debt without the gateway check. It also reads `GET /attention`, nothing else. Unset,
    or equal to the issuer's token, answers 503 to every `/resolve` (the issuer is unaffected).
  - Gauge `imani_payments_card_needs_attention{reason}`, every reason bound at zero, a failed
    poll holds the last values (#268). `refunded_after_issue` and `disputed` count unacknowledged
    refund/dispute facts on rows with a coupon (informational, the status never changes).
  - `imani_payments_paid_unissued` keeps counting NEEDS_ATTENTION rows: the buyer still holds
    nothing confirmed.
  - Migration V17 adds `attention_reason`, `attention_detail`, `attention_at`, `lease_expiries`,
    `resolved_by`, `resolution_note`, `resolved_at`, `reversal_acknowledged_at`.

## [0.20.0] - 2026-10-15

No migrations, no new required configuration.

### Added

- **Payment metrics (imani-deploy#210, #268).** `imani_payments_total{source,status,reason,currency}`,
  `imani_payment_amount_minor_total`, `imani_payment_duration_seconds`,
  `imani_payment_webhooks_total{source,outcome}` and `imani_stripe_connect_events_total{event}` on
  `/actuator/prometheus`, for card (Stripe checkout initiated/refused, paid, refunded, disputed,
  issued/issue_failed, paid-to-issued time), Stripe webhooks (received, verified,
  signature_rejected, processed, duplicate, failed), Stripe Connect (onboarding, charges enabled
  lost/gained) and lightning (succeeded). Series are pre-registered at zero. Every label is a
  closed enum or an ISO-3 currency: no pubkey, session, `pi_` or amount reaches a label.
- **Paid-not-issued gauges.** `imani_payments_paid_unissued` and
  `imani_payments_paid_unissued_oldest_seconds` (`source=card`), re-derived from `stripe_purchase`
  every 30 s with index-backed queries, so they survive restarts.

### Notes

- A Stripe retry of a webhook that already failed counts as one failed payment, not one per
  delivery. The webhook counter still counts every delivery.
- A metrics failure never fails a payment: every meter interaction is guarded.

## [0.19.0] - 2026-10-15

### Added

- **Buyer return URLs for coupon purchases (imani-wallet#267, #266).** New
  `stripe.purchase-success-url` / `stripe.purchase-cancel-url` (`STRIPE_PURCHASE_SUCCESS_URL` /
  `STRIPE_PURCHASE_CANCEL_URL`). Coupon purchases (`createPurchaseSession`) use them and fall back
  to `stripe.success-url` / `stripe.cancel-url` when unset. The mint-quote Checkout flow and
  Connect onboarding keep their own URLs.

### Fixed

- **A guest could pay by card and receive nothing (imani-wallet#267, #266).**
  `POST /api/v1/checkout/purchase` now refuses a missing or malformed `buyerPubkey` (anything but
  64 hex after trim/lower) with **422** "Create a wallet first to buy a voucher by card", before
  the account lookup and before any Checkout Session exists. Cashlink (claim-link) delivery is
  not wired for card purchases yet, so a guest buyer had no way to receive the coupon.

## [0.18.1] - 2026-10-09

### Fixed

- **`payment_adapter_paid_unforwarded` can resolve again: it no longer counts given-up or
  zero-amount quotes ([#259](https://github.com/398ja/payment-adapter/issues/259)).**
  `countPaidButNotForwarded` now counts only `PAID` quotes with no `mint_notified_at` that the
  sweep is still retrying (`forward_gave_up_at IS NULL`) and that owe something
  (`amount IS NULL OR amount > 0`). Before this change, the nine zero-amount k6 rows from
  2026-09-23 held the critical `PaymentAdapterPaidUnforwarded` alert firing on staging
  indefinitely, under a broad silence that would also have muted a real regression.
  - Given-up rows are still a liability (#246). They are now counted only by
    `payment_adapter_forward_given_up`, so the two gauges are disjoint. imani-deploy alerts on
    that gauge separately, at lower severity.
  - Zero-amount rows owe the mint nothing and the mint refuses them (`invalid_amount`), so they
    are excluded from both gauges. A `null` amount is still counted, because an unknown amount
    is not the same as nothing owed.
  - **Operators:** after deploying, `payment_adapter_paid_unforwarded` and
    `payment_adapter_forward_given_up` on staging should both read 0. Then the staging silence
    on `PaymentAdapterPaidUnforwarded` can be expired. Any existing dashboard that read
    `paid_unforwarded` as "including given-up" should sum the two series instead.

## [0.18.0] - 2026-10-07

### Security

- **Stripe coupon purchases register their payment request and discharge only on matching
  facts** (imani-gateway-core#131, imani-wallet#160 review). `RecordingPurchaseListener` now
  calls `PUT /api/v1/atomic/fulfilment/{id}` with `{recipientPubkey, issuerId, amount, unit}`
  as soon as the debt is recorded, and `PurchaseDischargeService` discharges only when the
  gateway's answer names the buyer, the stall, the purchase's unit and at least its amount.
  Previously a 1-sat send to oneself carrying the request id could discharge a buyer's debt.
  A 404/405 from an older gateway is logged and the purchase is still recorded; such a
  gateway's bare `fulfilled` is treated as unverifiable (503), not as a discharge. Purchases
  recorded before this change register the first time discharge sees `reason: unregistered`.
  See `docs/reference/purchase-fulfilment.md`.
- **`ISSUED` purchases whose discharge could not be verified are now re-checked** (#260
  review). `IssuedPurchaseRecheck` re-runs discharge for `ISSUED` rows with back-off (15 min,
  50 per sweep, 14-day horizon). Before this, a 503 from `/discharge` left the row `ISSUED`
  for good, so "safe in either deploy order" was not true.
- A late registration that times out, fails or meets an older core (404/405) now makes the
  discharge `UNVERIFIABLE` (503), not `REFUSED` with the issuer blamed.
- Registration now happens after the recording transaction commits, so the HTTP call no
  longer holds a DB transaction open.
- **Only requests this service registered itself discharge a purchase**
  (imani-gateway-core#131, fb2b76a). Registration is first-writer-wins and open to any NIP-98
  key, so a squatter could register a request's terms first and our `PUT` would get 200.
  `PurchaseDischargeService` now also requires the answer's `creatorPubkey` to equal this
  service's signing key, refusing otherwise. An answer without `creatorPubkey` (older core)
  is `UNVERIFIABLE` (503), as for any answer lacking the facts to check.

## [0.17.3] - 2026-10-05

### Fixed

- **RECEIVE quote lookups no longer fail on every call against phoenixd
  ([#256](https://github.com/398ja/payment-adapter/issues/256)).** 0.17.2 decodes a
  RECEIVE quote's invoice through phoenixd `/decodeinvoice` and looks the payment up under
  `GET /payments/incoming/{paymentHash}`, but phoenixd-java 0.3.0's `DecodeInvoiceResponse`
  marked `paymentHash` `@JsonIgnore`, so the hash always read as null. Every such lookup threw
  `PaymentStatusUnavailableException` (`phoenixd_lookup_failed`) and the mint answered 500. This hit
  real phoenixd as well as the staging mock. phoenixd-java is now 0.3.3 (phoenixd-java#68), which
  reads the hash and ignores unknown fields. Regression tests decode a real phoenixd
  `/decodeinvoice` answer and run the lookup end to end against phoenixd-mock.

## [0.17.2] - 2026-10-04

### Fixed

- **A paid quote is no longer reported unpaid when its lookup fails transiently
  ([#253](https://github.com/398ja/payment-adapter/issues/253)).** `PhoenixdGateway.checkPaymentStatus`
  swallowed any quote-lookup failure and fell through to the Payment-record lookup, whose 404 became
  `InvoiceNotPaidException` (the mint's 20001). A timeout, connection reset or 5xx on a PAID quote
  therefore read as "not paid", and a caller past the quote's expiry could forget a paid voucher
  (imani-gateway-customer#171). Only a definite answer now means unpaid. A stored quote that is not
  PAID with no Payment record returns `false` (the mint answers 200 with state `UNPAID`); a 404 for
  both the quote and its Payment still throws `InvoiceNotPaidException`. Any other lookup failure
  throws the new `PaymentStatusUnavailableException` (state UNKNOWN, logged at WARN with the quote's
  ref), which cashu-mint does not map to a NUT error code, so it answers 5xx and callers retry.

- **A paid invoice whose phoenixd webhook was lost is no longer reported unpaid
  ([#253](https://github.com/398ja/payment-adapter/issues/253)).** The store learns of an incoming
  payment only from phoenixd's webhook, so with the change above a lost webhook made a paid RECEIVE
  quote a definite `false`, and a caller past the quote's expiry would forget a paid voucher. Before
  answering unpaid for a RECEIVE quote with no Payment record, `checkPaymentStatus` now asks phoenixd
  directly (`GET /payments/incoming/{paymentHash}`, the hash decoded from the quote's invoice).
  phoenixd says paid: the quote is marked PAID through a state-only PATCH (`QuoteClient.markPaid`),
  phoenixd's callback is replayed to the adapter's own webhook so the mint is told exactly as the
  webhook would have (signed forward, `mintNotifiedAt` stamp, reconciler fallback), and the answer is
  `true`. phoenixd says unpaid or holds no such payment: `false`. phoenixd unreachable or 5xx:
  `PaymentStatusUnavailableException` (unknown). SEND quotes are not looked up.

- **The reconcile no longer depends on the webhook replay, and nothing after "paid" can undo it
  ([#253](https://github.com/398ja/payment-adapter/issues/253) review).** cashu-mint builds
  `PhoenixdGateway` by reflection, so `@Value` never applies and `webhook.base_url` is the bundled
  `http://localhost:9090/webhook`, where nothing listens inside the mint: the replay would always be
  refused. The answer never depended on it (the PAID stamp makes every later check, the mint's
  status task and `MintTask` read paid), and now the replay goes to the adapter the REST clients
  already use (`GATEWAY_API_BASE_URL` + `/webhook/phoenixd`), the same host that just accepted the
  stamp. A refused or failed replay is a WARN `reconcile_replay_failed`, not an `[alert]`, and
  `PaidQuoteForwardReconciler` re-delivers it. A received amount that does not fit an `int` no
  longer throws out of the reconcile (`Math.toIntExact`) as an error; it falls back to the invoiced
  amount and the answer stays paid.
- **A CONFIRMED quote or payment reads paid.** CONFIRMED is the state after PAID; checking only
  PAID reported it unpaid.

### Security

- **Quote ids are no longer logged ([cashu-mint#531](https://github.com/398ja/cashu-mint/issues/531)).**
  A quote id is a bearer claim on the customer's payment. `PhoenixdGateway` and the REST clients it
  calls (`QuoteClient`, `PaymentClient`, `AbstractBaseClient`) now log a `quote_ref` (`q:` plus the
  first six bytes of SHA-256, the format imani-gateway-customer uses) instead of the id, the URL that
  carries it, or the entity body whose `toString` prints it. `PaymentStatusUnavailableException`'s
  message carries the ref too; the id stays available as `getQuoteId()`.
- **The unknown answer no longer chains the id.** `PhoenixdGateway` logged `cause.getMessage()` and
  chained the cause, and a RestTemplate I/O error's message is
  `I/O error on GET request for ".../findByQuoteId?quoteId=<raw id>"`. It now logs the cause's
  class name only and chains a redacted copy (class name and stack trace, no message, no nested
  causes).
- **`GatewayQuote` and `GatewayPayment` `toString` print a `quoteRef`, never the quote id**, the
  invoice id (the same value for phoenixd), the preimage or the idempotency key. This closes the
  class of leak where an entity is passed as a `{}` log argument, such as
  `AbstractBaseClient.create`, which logged the quote where it meant the resource name (also
  fixed). Equality is unchanged.
- **The remaining log lines and exception messages that carried a raw quote id** (the webhook
  forwarders, `PhoenixWebhookHandler`, `PhoenixWebhookValidator`, `MintWebhookForwardRetrier`,
  `PaidQuoteForwardReconciler`, `StripeGateway`, `StripeWebhookHandler`, `DummyGateway`) now carry
  the `quote_ref`.

### Notes for operators

- Takes effect in the mint only once cashu-mint depends on this release: cashu-mint pins
  `payment-adapter.version` to 0.17.0 in its root `pom.xml`, which it embeds as
  `payment-adapter-ln-phoenixd`, `payment-adapter-common` and `payment-adapter-webhook`.
- The phoenixd lookup runs inside the mint, so the mint's `phoenixd.base_url`, `phoenixd.username`
  and `phoenixd.password` must reach phoenixd's HTTP API, as they already must for invoice creation.
- The replay needs no new setting: it uses the mint's existing `GATEWAY_API_BASE_URL`
  (`http://payment-adapter:8080` on staging and test). Where a replay still fails, the adapter's
  `PaidQuoteForwardReconciler` is the fallback, which only runs with
  `MINT_WEBHOOK_RECONCILE_ENABLED=true` on the payment-adapter (set on staging; not set in
  imani-deploy's `docker-compose.prod.yml`, where the default is `false`).

## [0.17.1] - 2026-09-27

### Fixed

- **A purchase is claimed before it is minted, so two issuers cannot both mint it
  ([imani-wallet#96](https://github.com/398ja/imani-wallet/issues/96)).** `POST
  /api/v1/purchases/{eventId}/claim` moves a row from `OWED` (or `ISSUING` whose lease lapsed) to
  `ISSUING` with a lease (`purchase.claim.lease-seconds`, default 600) in one conditional
  `UPDATE`: 200 means mint it, 409 means another worker holds it. `GET /owed` also lists lapsed
  claims, so a worker that died mid-mint does not strand the purchase. `recordFailure` never sends
  an `ISSUED` row back to `OWED`, a late report from a worker whose claim lapsed cannot release
  another worker's live claim, and an ambiguous outcome keeps the claim to lapse. `OwedPurchase`
  now carries the `processorReference` (payment intent) for the coupon's issuance warrant.
  Flyway `V13` adds `claimed_until` / `claimed_by`.

## [0.17.0] - 2026-09-26

### Added

- **`Gateway.createMintQuote(quoteId, amount, description)`: create a mint quote under an id the
  caller has already chosen.** Lets a caller write its own durable record of the quote *before*
  the invoice is raised, which is the only order that makes a failed write safe.

  Raising an invoice is irreversible: it is payable the moment it exists and no gateway here can
  withdraw it. cashu-mint recorded its voucher quote *after* raising the invoice, so a failed write
  left a payable invoice with no record, the customer paid, and the payment arrived at a mint that
  had already refused the request. That stranded twelve paid voucher quotes on staging
  (cashu-mint#469). With the id chosen first, the mint writes its record and only then raises the
  invoice, so a failed write refuses the quote while nothing is yet payable.

  `PhoenixdGateway` implements it. It already used one UUID for both `quoteId` and phoenixd's
  `externalId`, so honouring a supplied id changes nothing about how the invoice is created or how
  its payment webhook is matched: only who picks the value. The two-argument form now delegates to
  it with a fresh UUID. A blank id is refused before any invoice is raised.

  **The interface default throws `UnsupportedOperationException` rather than falling back** to the
  two-argument form. A fallback would return a gateway-generated id different from the one passed
  in, the caller's record would then name an invoice that does not exist, and the failure this
  method exists to prevent would simply move one step later. `CashGateway`, `StripeGateway` and
  `DummyGateway` inherit the refusal. None serves cashu-mint's voucher path: its `bolt11` and
  `bolt11.sat` gateway keys map only to `PhoenixdGateway`, in both `rest.properties` and
  `proto.properties`, and staging does not override them. A future config pointing voucher quotes
  at one of them would fail loudly at quote creation rather than stranding a payment.

  Minor rather than patch: a new interface method. Source-compatible for every implementation,
  since it is a default.

## [0.16.3] - 2026-09-24

### Fixed

- **A payment the mint will never accept was re-delivered forever.** `PaidQuoteForwardReconciler`
  retried every PAID quote on every sweep with no notion of giving up, so nine quotes stranded by
  the mint's zero-amount fee bug produced thousands of refusals. The count on the dashboard was
  retries, not new damage, which is what made it look like an ongoing outage.

  Adds `forward_attempts` and `forward_gave_up_at` (V12), a cap after which a quote is left alone
  and reported once at ERROR, and the `payment_adapter_forward_given_up` gauge so a poisoned
  payment is visible rather than merely quiet.

- **The give-up cap was unreachable on the path that needed it most.** `retryForward` incremented
  the attempt count in memory, and a THROW left the row unpersisted, so the next sweep read the
  old count and the loop stayed unbounded. A refusing mint was capped; a failing one was not.
  The count is now persisted in the catch block.


## [0.16.2] - 2026-09-23

### Fixed

- **A settled payment could be silently reverted to PENDING, and the mint would then refuse to
  issue.** `PhoenixWebhookHandler.recordMintNotified` stamped one bookkeeping field by calling
  `updateQuote`, which PUTs the *whole* object. The object was read at the top of the request and
  carried whatever `state` held at read time; phoenixd marks the invoice paid inside that window,
  so the PUT wrote back a stale `PENDING`. The mint then answered `20001 Invoice not paid` for a
  payment that had settled, and three staging sales died at the finalisation poll while every HTTP
  call in the flow returned 2xx.

  It is a race, which is why it went unnoticed for so long: one sale that morning won by 23ms and
  three that afternoon lost by 0-2ms. The historical 244 PAID against 4,375 PENDING receive quotes
  is what that coin flip looks like at scale.

  Fixed with a targeted partial update (`QuoteClient.stampMintNotified`). Re-reading before the PUT
  would only shrink the window; a field the request never mentions cannot be clobbered however the
  two writers interleave. `updateQuote` remains for `StripeWebhookHandler`, which sets `state`
  deliberately, and now documents what it costs to use it for a single field.

- **The stamp's result is checked rather than assumed.** A partial update the server accepts and
  does not apply is the same shape as the defect above, so a 2xx is not treated as proof. A lost
  write logs `[alert] mint_notified_stamp_lost`.

- **A null quote id is rejected** instead of building `/quote/null`, which 404s into a caught and
  logged warning — a write silently not happening.

### Changed

- **`AbstractBaseClient` now uses `JdkClientHttpRequestFactory`.** The default
  `SimpleClientHttpRequestFactory` rejects PATCH outright (`Invalid HTTP method: PATCH`), so the
  partial update above could not have been sent at all. Chosen over Apache HttpClient because this
  module's classpath carries no httpclient, and adding one would put a new artifact in every
  consumer.

- **HTTP reads are bounded at 30 seconds.** Neither factory bounds a read by default, and these
  clients run on a webhook thread while a payment is in flight.

### Notes for operators

- No schema change, no migration, no configuration change.
- Quotes stranded by the old behaviour are repairable through the adapter's own REST API: PATCH
  `/quote/{id}` with `{"state":"PAID"}`. The mint re-reads quote state on every poll, so a repaired
  quote becomes issuable immediately — verified on staging against a still-PENDING control.
- The two new `[alert]` lines are genuinely rare. Unlike `payment_missing`, neither fires on a
  healthy payment; a test asserts that a concurrent settlement raises nothing.

## [0.16.1] - 2026-09-22

### Security

- **BouncyCastle 1.84 -> 1.85 for CVE-2026-8763 (CRITICAL)**, via `imani-bom` 0.1.98. X.509
  Name Constraints can be bypassed with a trailing dot in an `rfc822Name` or URI, so a
  certificate can assert a name the constraint exists to forbid.

- **A real-looking credential removed from test resources.** `phoenixd.password` held a
  64-hex value here and in cashu-mint's history via a since-deleted copy of the same file.
  Staging runs `phoenixd-mock`, so there is most likely nothing behind it — and "most likely"
  is the problem, because neither a reader nor a scanner can tell a dead credential from a
  live one.

  Replaced with an obvious placeholder rather than allowlisted: allowlisting would teach the
  scanner to ignore exactly the shape a real leak takes. The value remains in git history in
  both repositories; if phoenixd is ever pointed at a real node, this password must not be
  the one used.

### Fixed

- **Quietening the absent-row case had also quietened failed writes.** 0.16.0 stopped every
  webhook logging a stack trace for an empty `payment` table, which was right — three of
  those had to be ruled out before the real defect in cashu-mint#462 could be seen — but the
  `NotFound` catch covered both the lookup *and* the update.

  So a 404 from the **write** — a row deleted between the read and the write, or a client
  pointed at a stale path — was logged at debug and discarded, making a lost state transition
  indistinguishable from a row that was never there. A failed read means there is nothing to
  do; a failed write means a payment state transition was dropped.

  Now split: `NotFound` on the lookup returns quietly, anything else on the lookup is an
  error, and the write has its own catch that always logs at ERROR with the state it was
  trying to set.

### Changed

- `imani-bom` 0.1.81 -> 0.1.98.

## [0.16.0] - 2026-09-22

Settled payments the mint was never told about (398ja/cashu-mint#462).

### Fixed

- **A forward to the mint could fail and leave no trace.** `HttpMintWebhookForwarder`
  retries three times and then returns `false`; `PhoenixWebhookHandler.forwardToMint`
  discarded that boolean. A payment the mint never heard about looked exactly like one it
  did — the quote sat `PAID`, the customer's money was taken, and the only record was a
  log line.

  Measured on staging: 240 quotes `PAID`, 152 `accepted` webhook events in the mint, and
  **7 quotes the mint has a row for and no webhook at all** — 460 sat, oldest three weeks.
  One of them is a `mint_quote` still reading `UNPAID` while the adapter holds the money.

- **No `@Scheduled` method in this application ever ran.** `@EnableScheduling` was declared
  only on `CashGatewayConfig`, an unrelated config in another module, so scheduling here
  existed as a side effect of that bean happening to load. It is now on the application.

  The failure is the quiet kind: a `@Scheduled` bean still constructs and still registers
  its gauge, so `payment_adapter_paid_unforwarded` published a confident `0.0` while the
  database held 88. A missing series would have been noticed; a zero reads as "no money
  stranded" and is strictly worse than publishing nothing.

- **A missing `payment` row is no longer logged as an error.** Spring Data REST answers 404
  for an empty `Optional`, so `getByPaymentId` throws rather than returning null. On a
  deployment that does not populate that table — staging has zero rows — every webhook
  logged a stack trace at ERROR for a normal condition. Three fired during this
  investigation and had to be ruled out before the real defect was visible.

- **The sweep's settings had no property bindings**, only `@Value` defaults, so an
  operator could not enable it without changing code. A flag that cannot be reached from
  the environment is not a flag. `mint.webhook.reconcile.*` now binds
  `MINT_WEBHOOK_RECONCILE_*`, and still defaults to off.

### Added

- **`quote.mint_notified_at`** (`V11`). NULL on a `PAID` quote now means precisely "money
  taken, mint not told". Nothing on either side recorded the forward before, so nothing
  could reconcile it.
- **`PaidQuoteForwardReconciler`** — a sweep that re-delivers settled payments past a grace
  period. Safe to retry: the mint's webhook is idempotent on
  `(provider, provider_event_id)`, so a payment that did arrive is classified `duplicate`
  and nothing is double-funded.
- **`payment_adapter_paid_unforwarded`** — the gauge has to live here, because the adapter
  is the only side that knows a payment happened. A mint-side gauge cannot express this,
  which is exactly why cashu-mint#459's gauge reads zero while these sit stranded.

### Notes for operators

- **The sweep is disabled by default** (`mint.webhook.reconcile.enabled=false`).
  Re-delivering payments taken weeks ago mints value against them, including one whose mint
  quote still reads `UNPAID`. That is an operator's decision, not a side effect of deploying.
- **Run the cross-service back-fill before enabling it, or before trusting the gauge.**
  Historical rows are deliberately left NULL, so on an existing deployment the gauge reads
  the whole `PAID` backlog rather than the stranded part of it. The honest back-fill stamps
  `mint_notified_at` for each `PAID` quote that has an `accepted` row in
  `cashu_mint.webhook_event`. A migration here cannot see the mint's tables, so it is a
  one-off operator step across two databases.

## [0.15.0] - 2026-09-09

Card purchases: a shopper buys a coupon from a stall, paying the stall directly.

### Added
- **Coupon purchases as direct charges on the stall's connected account.** The
  platform key signs and `Stripe-Account` decides whose money it is, so the stall
  is merchant of record and Imani never holds the funds. No stall hands over a
  Stripe key (ADR).
- **A purchase API that refuses before the card form.** `POST /api/v1/checkout/purchase`
  answers "this stall does not take card payments", "cannot accept card payments yet"
  or "has no currency configured" rather than letting a customer discover it at Stripe.
  Public and unauthenticated, so it carries an amount ceiling.
- **A paid purchase is recorded as a debt the issuer works off**, and discharged only
  when the gateway confirms issuance. A failure leaves a recoverable debt rather than
  a lost sale.
- **The card flows run against `stripe-mock`** with no Stripe account at all, behind a
  boot guard that refuses any api-base not naming a known local mock.

### Fixed
- **Connected accounts now ask Stripe for `card_payments`.** Accounts were created with
  a type and a country and no capabilities, and Stripe requests none by default. Express
  grants `transfers` on its own, and transfers ALONE set `charges_enabled` — so an
  account reporting `charges_enabled: true`, `payouts_enabled: true`,
  `details_submitted: true` and no requirements due could not accept a card. Every
  signal said ready. The refusal arrived as a 400 inside Stripe's hosted checkout,
  after a buyer had typed their card, with nothing logged here because nothing here
  was called.
- **`chargesEnabled` now means "can take a card today".** Narrowed to require an active
  `card_payments` capability, in BOTH snapshot paths — the API client and the
  `account.updated` webhook, the latter of which writes straight to the database and
  would otherwise have restored the old lie on the event most likely to follow
  onboarding. The rule lives once, in `CardChargeCapability`, and a test fails the
  build if any other production file reads `charges_enabled` raw.
- **The service refuses to start with Connect on and the gateway off.** Only
  `stripe.connect.enabled` set meant a stall could connect, publish `acceptsCards`, and
  every shopper hit a controller that was never registered. A 404 reached a customer
  and the stall had no way to see it.
- **A stored account id the current key cannot use is recovered from.** Real Stripe
  answers 403 `account_invalid`, not 404, so the existing recovery never ran and
  switching keys left every stall permanently broken with no route forward from the UI.
- **Two ways past the purchase API's only guard are closed.** The filter read the raw
  request URI and was registered on the protected prefix; both were weaker than they
  looked.

## [0.14.2] - 2026-08-29

### Fixed
- **A missing payment record is a 404, not a null.** 0.14.1 routed RECEIVE quotes past the
  payment lookup with a null check, but `PaymentClient.getByQuoteId` uses
  `RestTemplate.getForEntity`, which throws `HttpClientErrorException.NotFound`. The null branch
  was therefore unreachable and the webhook still failed. Now caught. The test stubs the throw
  rather than a null, which is what the real client does.

## [0.14.1] - 2026-08-29

### Fixed
- **Money arriving into a RECEIVE quote is now reported to the mint.** `PhoenixWebhookHandler`
  required a `GatewayPayment` row, but that is only created by `PhoenixdGateway.pay()` when the
  gateway pays an invoice OUT. A mint quote is the opposite direction and has no payment row by
  design, so every incoming-payment webhook died on "Payment not found" while the quote sat
  `PAID` — the mint never recorded funding and issuance failed with `funding_required`. For a
  RECEIVE quote the quote itself is now validated and forwarded.

## [0.14.0] - 2026-08-29

### Fixed
- **The phoenixd webhook path is on the app's classpath again.** `payment-adapter-rest`
  depended only on the Stripe modules, so `PhoenixWebhookHandler` and
  `MintWebhookForwarder` were not in the image; `@WebServlet("/webhook/phoenixd")` had no
  `@ServletComponentScan` to register it; and `WebhookRegistry` builds handlers through
  `ServiceLoader`, which can only use a no-arg constructor, so the registered handler's
  `mintForwarder` was always null and the forward was skipped silently. Payments therefore
  never reached the mint and voucher issuance failed with `funding_required`.
- Removed a cyclic dependency: `payment-adapter-ln-phoenixd` declared a dependency on
  `payment-adapter-rest` that it never imported.

### Changed
- phoenixd-java 0.2.0 -> 0.3.0, phoenixd-mock 0.1.4 -> 0.3.0.

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Changed

- Inherits dependency versions from `imani-bom` 0.1.77 (was 0.1.76), which carries the
  2026-09-13 AppSec remediation: `imani-security` 0.2.0, `imani-gateway-api` 0.8.0 and
  wallet-lib 0.2.0. See `imani-docs/security/appsec-2026-09-13/` for the register of findings.

### Fixed

- `/actuator/prometheus` no longer returns 404. The Prometheus registry has been
  on the classpath all along, but `prometheus` was missing from
  `management.endpoints.web.exposure.include`, so every metric this service
  recorded was unreachable. Nothing failed, because a service whose metrics
  cannot be scraped looks exactly like a service that is idle. Confirmed against
  the running staging container before and after.

### Added

- `ActuatorPrometheusExposureTest`, which both boots the app and asserts the
  endpoint serves exposition text, and reads the *shipped* configuration from the
  source tree. Both halves are needed: `src/test/resources/application.properties`
  shadows the shipped file, so the boot test alone would only prove the test
  config. Confirmed to fail on the original 404. `ActuatorSharedPortExposureTest`
  additionally boots with the ports shared, the way production runs, which is
  the arrangement a separate-port test cannot exercise.
- Common metric tags `application=payment-adapter` and `env`, matching the labels
  the mint applies, so one Grafana dashboard can filter across both services.

### Changed

- `management.server.port` is now configurable via
  `PAYMENT_ADAPTER_MANAGEMENT_PORT`, defaulting to the API port so existing
  container healthchecks and probes keep working. Operators should split it in
  any externally reachable environment, since `/actuator/prometheus` exposes
  payment volumes and gateway failure counts. `management.server.address` is
  deliberately not set: Spring Boot refuses to start when it is present while
  the management and server ports are the same, which is the default.
- Updated cashu-lib to 0.21.0 (NUT-11 P2PK secret validation). Validation is fail-closed:
  a malformed P2PK lock is now rejected at parse time rather than accepted and misbehaving later.

## [0.13.2] - 2026-06-06

### Fixed
- **Stripe refunds recorded the original charge amount, not the refunded total.** `handleChargeRefunded` set `refundedAmountMinor` from the charge `amount`; it now parses Stripe's `amount_refunded` field (via a new `StripeWebhookPayload.refundedAmountMinor`), so partial refunds record the actual refunded value. [PR #229 review]

### Documentation
- README: `stripe.default-currency` is a currency code (e.g. `usd`), not a minor-units amount. [PR #229 review]
- `docs/reference/configuration.md`: webhook tolerance is read from the `STRIPE_WEBHOOK_TOLERANCE_SECONDS` environment variable (the verifier is instantiated via `ServiceLoader`, outside Spring), not a Spring property. [PR #229 review]

## [0.13.1] - 2026-06-06

### Fixed
- **V6 Flyway migration crashed on fresh databases.** `V6__add_quote_created_at.sql` did `ALTER TABLE quote …`, but `quote` is created by Hibernate `ddl-auto`, not by an earlier migration — Flyway runs first, so on a fresh DB (CI/tests, clean deploy) the table didn't exist yet (`Table "QUOTE" not found`). Now guarded with `ALTER TABLE IF EXISTS` (H2 2.x + PostgreSQL), making it a safe no-op there while still adding the column on environments where `quote` predates it.
- **Stripe webhooks always failed (`StripeWebhookHandler` had null repositories).** `WebhookRegistry` discovers handlers via `ServiceLoader`, so Spring never invoked the `@Autowired` setters and every Stripe payment webhook failed `ensureDependencies()`. Added `StripeWebhookHandlerConfiguration` which registers a Spring-wired handler, replacing the ServiceLoader stub.
- **Stripe/card quotes skipped strict expiry enforcement.** `StripeGateway` persisted `created_at` but didn't override `Gateway.getCreatedAt()`, so callers fell back to `null` and never enforced `createdAt + expiry`. Added the override (mirrors `PhoenixdGateway`).
- **First-time failing Stripe Connect webhooks left no audit record.** The `@Transactional` `handleWebhook` rolled back the just-inserted PROCESSING row, and the `REQUIRES_NEW` failure handler only did `findById` (couldn't see the uncommitted row), so no FAILED record persisted. `markFailed` now upserts — creating the FAILED record in the new transaction when absent.

## [0.13.0] - 2026-06-05

### Added
- `Gateway.getCreatedAt(quoteId)` default port returning `Instant` (default: `null`). Lets cashu-mint's `MintTask` enforce strict NUT-04 quote expiry by computing `createdAt + getPaymentExpiry()` — required by spec 041 REQ-MINT-3 (client-side voucher minting).
- `GatewayQuote.createdAt` JPA column (`@Column(name = "created_at") Instant`) auto-populated by a `@PrePersist` hook. Nullable for backward compatibility — pre-existing rows decode cleanly and the mint falls through to permissive behaviour for those.
- `PhoenixdGateway.getCreatedAt(String)` override — looks up the JPA row and returns `createdAt`.

### Changed
- None of the additions are breaking. The new interface default method preserves binary compatibility for existing `Gateway` implementations; the new JPA column is additive.

## [0.12.0] - 2026-03-22

### Added
- Stripe Connect onboarding flow with `createOrResume`, `refresh`, `getStatus`, and `disconnect` endpoints
- `StripeConnectClient` interface and `StripeSdkConnectClient` implementation for Stripe Account API
- `StripeConnectController` REST endpoints for merchant account lifecycle management
- `StripeConnectExceptionHandler` with structured error responses and exception codes
- `StripeAccountSnapshot` record for mapping Stripe Account API responses
- `StripeConnectConfig` for Stripe Connect bean configuration
- Webhook handling for `account.updated` and `account.application.deauthorized` events with idempotent processing
- `details_submitted`, `requirements_due`, `disabled_reason`, `country`, and `email` fields on `ConnectedStripeAccount` entity
- Flyway V5 migration to extend `connected_stripe_account` table with new columns
- Integration tests for `StripeConnectService` with mocked Stripe client

### Fixed
- V5 Flyway migration H2 compatibility by splitting multi-column `ALTER TABLE` into individual statements
- Stripe settlement gated on `payment_status` for async payment methods
- `paymentStatus` assertion added to amount-mismatch integration test

## [0.11.0] - 2026-03-21

### Added
- `payment-adapter-stripe` aggregator with gateway, webhook, and connect modules
- `StripeGateway` with hosted Checkout Session quote creation and persisted pending payment records
- Stripe persistence entities and Flyway migration for payment references, processed webhook events, and connected accounts
- `StripeWebhookHandler` with signature verification, duplicate-event tracking, and quote/payment reconciliation
- Stripe configuration properties, documentation, and tests for gateway, webhook, and connect flows
- `QuoteClient.updateQuote()` method for PUT requests on quote entities

### Fixed
- `@Autowired` annotation on `CashWebhookHandler` repository setter
- Dockerfiles and compose configuration for new module structure
- Invalid customer pubkey handling in cash receipt flow

## [0.10.0] - 2026-02-18

### Added
- `customerPubkey` field on `CashInvoice` entity and `PaymentNotification` DTO
- `POST /cash/invoice/{ref}/intent` endpoint on `CashPaymentController`
- `customerPubkey` field on `CashInvoiceResponse` DTO
- `unit` field on `PaymentNotification` for currency denomination

### Fixed
- Maven profile defaults inverted so `-P integration-tests,e2e-tests` activates both suites correctly
- Test compilation for `GatewayWebhookForwarder` dependency across integration and E2E modules
- `FlywayMigrationIT` updated for `customer_pubkey` column expectation
- Surefire/Failsafe plugin configuration in `payment-adapter-cash-gateway` to respect profile-based test skipping

## [0.9.0] - 2026-02-18

### Added
- `payment-adapter-test` aggregator module with Testcontainers PostgreSQL
  - `payment-adapter-test-integration`: 61 integration tests (repositories, services, migrations, webhooks, rate limiter)
  - `payment-adapter-test-e2e`: 50 end-to-end tests (REST flows, QR codes, SSE events, concurrency, error handling)
- Maven profiles for selective test execution (`-P integration-tests`, `-P e2e-tests`)
- `CashInvoiceService` for cash invoice business logic
- `CashRateLimiter` with token bucket rate limiting for invoice creation
- `NostrClient` and `WebSocketRelayConnection` for Nostr relay communication
- `Nip44EncryptionService` for NIP-44 payload encryption
- `EphemeralKeyPair` for per-invoice cryptographic key generation
- `CashPayloadCodec` and `NfcNdefBuilder` for cash payment URI encoding
- `NostrEventBase` for Nostr event construction and signing
- `CashEventFilter` for filtering cash-related Nostr events
- `CashReceiptStatus` enum for receipt state tracking
- `CashInvoiceRepository`, `CashIntentRepository`, `CashReceiptRepository` Spring Data interfaces
- Flyway migrations V1-V3 for cash invoice, intent, and receipt tables
- SSE endpoint `GET /cash/invoice/{ref}/events` for real-time status updates
- QR payload endpoint `GET /cash/invoice/{ref}/qr-payload` for URI content
- Unit tests for CashGateway, CashInvoiceStateMachine, NostrClient, EphemeralKeyPair, Nip44EncryptionService, CashWebhookHandler, and Nostr codec

### Changed
- Updated `cashu-lib.version` to 0.16.0
- Updated `nostr-java.version` to 1.2.1
- Refactored `CashPaymentController` to use `CashInvoiceService`
- Refactored `CashEventSubscriber` with relay lifecycle management and scheduled expiry checks
- Refactored `CashWebhookHandler` with validation and duplicate detection

## [0.8.0] - 2026-02-02

### Added
- `MintWebhookForwarder` interface for push-based payment notifications
- `HttpMintWebhookForwarder` implementation with retry logic and exponential backoff
- `PaymentNotification` DTO for forwarding payment confirmations to cashu-mint
- HMAC signature authentication for webhook forwarding
- Configuration properties `mint.webhook.url` and `mint.webhook.secret`
- Added log directory entries to `.gitignore` for payment adapter modules.

### Changed
- Updated `PhoenixWebhookHandler` to forward payments to mint via `MintWebhookForwarder`
- This enables real-time payment notifications to cashu-mint instead of polling
- Updated `nostr-java.version` to 1.2.1.
- Updated `cashu-lib.version` to 0.16.0.
- Moved `PaymentMethod` imports to the NUT-18 package.

### Removed
- Removed committed log files from the repository.

## [0.7.0] - 2026-01-25

### Added
- New `payment-adapter-cash` module for NIP-XX Cash Payments over Nostr
  - `payment-adapter-cash-nostr`: Nostr event types (kinds 5200-5204), URI codec
  - `payment-adapter-cash-gateway`: CashGateway implementation, QR code generation
  - `payment-adapter-cash-webhook`: CashWebhookHandler for processing intents
- CashInvoice, CashIntent, CashReceipt JPA entities in payment-adapter-model
- CashInvoiceStatus enum for state machine transitions
- REST API endpoints for cash payments:
  - `POST /cash/invoice` - Create new cash invoice
  - `GET /cash/invoice/{ref}` - Get invoice status
  - `POST /cash/invoice/{ref}/confirm` - Confirm cash received
  - `POST /cash/invoice/{ref}/cancel` - Cancel invoice
  - `GET /cash/invoice/{ref}/qr` - Get QR code as PNG
- CashInvoiceStateMachine for state transitions
- CashEventSubscriber for relay monitoring
- NostrCashUri codec for `nostr+cash://` URI scheme
- QRCodeGenerator using ZXing library
- nostr-java 1.2.0 integration for Nostr protocol operations

### Changed
- Restructured project to support multiple payment types
- Renamed payment-adapter-phoenixd module to payment-adapter-ln
- Added payment-adapter-ln-webhook for Lightning webhook handling
- Added payment-adapter-ln-dummy for testing
- Renamed project from payment-gateway to payment-adapter

## [0.5.0] - 2026-01-20

### Changed
- Renamed project from payment-gateway to payment-adapter (all module artifactIds and documentation updated)
- Added `/payment/search/findByQuoteId` endpoint to return payments by quote id using `GatewayPayment`.
- Improved webhook request validation: clarified missing `externalId` error and validation for numeric `amountSat`.
- Hardened logging to filter sensitive property keys more precisely and avoid leaking secrets.
- Configured Dependabot for Maven updates.

## [0.4.9] - 2026-01-10
### Changed
- Bumped project version to 0.4.9.
- Removed the `nostr-java-bom` import and now depend directly on `xyz.tcheeric:nostr-java` 1.2.0.
