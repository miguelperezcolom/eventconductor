package io.mateu.workflow.infra.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * A message kept for a {@code WAIT_FOR_MESSAGE} step with a {@code buffer} (see {@code BufferedMessageRepository}).
 * Declared here as well as in {@code V69__buffered_messages.sql}, for the schemas {@code ddl-auto} creates.
 */
@Entity
@Table(name = "buffered_message",
        indexes = {
                @Index(name = "idx_buffered_message_key_received", columnList = "subscription_key, received_at"),
                @Index(name = "idx_buffered_message_expires_at", columnList = "expires_at"),
                @Index(name = "idx_buffered_message_name_received", columnList = "message_name, received_at")
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class BufferedMessageEntity {

    @Id
    @Column(name = "id", length = 64)
    private String id;

    @Column(name = "subscription_key", length = 64, nullable = false)
    private String subscriptionKey;

    @Column(name = "message_name", length = 255, nullable = false)
    private String messageName;

    @Column(name = "correlation_key", length = 1024)
    private String correlationKey;

    @Column(name = "payload", columnDefinition = "TEXT")
    private String payload;

    @Column(name = "received_at", nullable = false)
    private LocalDateTime receivedAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;
}
