package xyz.tcheeric.payment.adapter.stripe.webhook.purchase;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripePurchase;

/**
 * Tells the stall and the voucher's holder that a card payment changed (imani-wallet#816).
 *
 * <p>Best effort and never fatal: the reversal is already recorded, and the gateway enforces it
 * whether or not anyone was told. A lost notice means a person learns at next render, which is
 * what happened before this existed.
 */
public interface CardPaymentNotifier {

    /** Deliver one notice to one pubkey. Must not throw into the caller. */
    void send(String recipientPubkey, CardPaymentNotice notice);

    /** Sends nothing: notices are off (no index URL or no key configured). */
    CardPaymentNotifier NONE = (recipient, notice) -> { };

    /**
     * The notices a change warrants, one per distinct recipient: the stall, and the holder the
     * purchase recorded. A holder who is the stall itself (a stall buying its own voucher) is told
     * once, as the stall.
     */
    static List<Addressed> plan(String eventId, StripePurchase row, CardPaymentNotice.Snapshot before) {
        long paid = row.getAmountMinor() == null ? 0L : row.getAmountMinor();
        Optional<CardPaymentNotice.Kind> kind =
                CardPaymentNotice.between(before, CardPaymentNotice.Snapshot.of(row), paid);
        if (kind.isEmpty()) {
            return List.of();
        }
        String stall = Hex.pubkeyOrNull(row.getStallPubkey());
        String holder = Hex.pubkeyOrNull(row.getRecipientPubkey());
        java.util.ArrayList<Addressed> out = new java.util.ArrayList<>(2);
        if (stall != null) {
            out.add(new Addressed(stall, CardPaymentNotice.of(kind.get(), CardPaymentNotice.Audience.STALL, eventId, row)));
        }
        if (holder != null && !holder.equals(stall)) {
            out.add(new Addressed(holder, CardPaymentNotice.of(kind.get(), CardPaymentNotice.Audience.HOLDER, eventId, row)));
        }
        return List.copyOf(out);
    }

    /** imani-wallet#816 review: claims a notice once, across concurrent deliveries and instances. */
    interface NoticeLedger {
        /** @return true the first time a notice id is claimed, false ever after */
        boolean claim(String noticeId);

        NoticeLedger NONE = id -> true;

        static NoticeLedger of(xyz.tcheeric.payment.adapter.core.model.repository.CardPaymentNoticeSentRepository repo) {
            if (repo == null) {
                return NONE;
            }
            return id -> {
                try {
                    return repo.insertClaim(id, java.time.Instant.now()) == 1;
                } catch (org.springframework.dao.DataIntegrityViolationException e) {
                    return false;
                }
            };
        }
    }

    record Addressed(String recipientPubkey, CardPaymentNotice notice) {
    }

    /** Runs {@code send} after the surrounding transaction commits, or now when there is none. */
    @Slf4j
    final class AfterCommit {
        private AfterCommit() {
        }

        static void run(List<Addressed> planned, CardPaymentNotifier notifier) {
            run(planned, notifier, NoticeLedger.NONE);
        }

        static void run(List<Addressed> planned, CardPaymentNotifier notifier, NoticeLedger ledger) {
            if (planned.isEmpty() || notifier == null || notifier == NONE) {
                return;
            }
            Consumer<Void> fire = ignored -> planned.forEach(a -> {
                try {
                    if (!ledger.claim(a.notice().noticeId())) {
                        log.info("card_payment_notice_duplicate kind={} audience={} notice={}",
                                a.notice().kind(), a.notice().audience(), a.notice().noticeId());
                        return;
                    }
                    notifier.send(a.recipientPubkey(), a.notice());
                } catch (RuntimeException e) {
                    log.warn("card_payment_notice_failed kind={} audience={} reason={}",
                            a.notice().kind(), a.notice().audience(), e.getMessage());
                }
            });
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                fire.accept(null);
                            }
                        });
            } else {
                fire.accept(null);
            }
        }
    }

    /** Pubkey shape check, the same rule the listener applies to the buyer's key. */
    final class Hex {
        private Hex() {
        }

        static String pubkeyOrNull(String raw) {
            if (raw == null) {
                return null;
            }
            String k = raw.trim().toLowerCase(java.util.Locale.ROOT);
            return k.matches("^[0-9a-f]{64}$") ? k : null;
        }
    }
}
