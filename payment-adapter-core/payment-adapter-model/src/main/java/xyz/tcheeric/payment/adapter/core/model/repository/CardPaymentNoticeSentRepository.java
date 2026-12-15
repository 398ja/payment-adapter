package xyz.tcheeric.payment.adapter.core.model.repository;

import java.time.Instant;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.CardPaymentNoticeSent;

/** imani-wallet#816: the sent-notice ledger. */
public interface CardPaymentNoticeSentRepository extends CrudRepository<CardPaymentNoticeSent, String> {

    /**
     * A plain insert, so a second claim of the same notice fails on the primary key instead of merging.
     * Its own transaction: it runs after the reversal committed.
     *
     * @throws org.springframework.dao.DataIntegrityViolationException when the notice was already claimed
     */
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "insert into card_payment_notice_sent (notice_id, sent_at) values (:id, :at)", nativeQuery = true)
    int insertClaim(@Param("id") String noticeId, @Param("at") Instant at);
}
