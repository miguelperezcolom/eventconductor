package io.mateu.workflow.infra.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.springframework.data.domain.Persistable;

import java.time.LocalDateTime;

/** A delivery of a message a step took (V73, {@code MessageDeliveryRepository}). Written once, never updated. */
@Entity
@Table(name = "message_delivery", indexes = @Index(name = "idx_message_delivery_taken_at", columnList = "taken_at"))
@Getter
@NoArgsConstructor
@AllArgsConstructor
public class MessageDeliveryEntity implements Persistable<String> {

    @Id
    @Column(name = "delivery_key", length = 64)
    private String deliveryKey;

    /** The step executions it was for, comma separated. */
    @Column(name = "taken_by", columnDefinition = "TEXT")
    private String takenBy;

    /** In UTC, as a plain TIMESTAMP like the engine's other columns. */
    @Column(name = "taken_at", nullable = false)
    private LocalDateTime takenAt;

    @Override
    @Transient
    public String getId() {
        return deliveryKey;
    }

    /** Always an insert: a second one of the same key must fail, not overwrite the first. */
    @Override
    @Transient
    public boolean isNew() {
        return true;
    }
}
