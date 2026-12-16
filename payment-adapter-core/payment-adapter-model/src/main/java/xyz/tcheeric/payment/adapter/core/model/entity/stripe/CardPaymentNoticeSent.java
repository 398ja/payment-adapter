package xyz.tcheeric.payment.adapter.core.model.entity.stripe;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.Data;
import lombok.NoArgsConstructor;

/** imani-wallet#816: a card payment notice that was claimed for sending. The primary key is the dedup. */
@Data
@NoArgsConstructor
@Entity
@Table(name = "card_payment_notice_sent")
public class CardPaymentNoticeSent {

    @Id
    @Column(name = "notice_id", nullable = false, length = 32)
    private String noticeId;

    @Column(name = "sent_at", nullable = false)
    private Instant sentAt;
}
