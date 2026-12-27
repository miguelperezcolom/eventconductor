package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.crypto.VariableEncryption;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Reminds, once per start, of the last step of an upgrade in Kafka mode with encryption keys: turning on
 * {@code workflow.encryption.seal-outbox-topic} when no engine before 2.60.0 is left.
 */
@Component
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@Slf4j
class OutboxTopicFormatNotice {

    private final ObjectProvider<VariableEncryption> encryption;
    private final boolean sealed;

    OutboxTopicFormatNotice(ObjectProvider<VariableEncryption> encryption,
                            @Value("${workflow.encryption.seal-outbox-topic:false}") boolean sealed) {
        this.encryption = encryption;
        this.sealed = sealed;
    }

    @PostConstruct
    void tell() {
        if (!sealed && encryption.getIfAvailable(() -> VariableEncryption.DISABLED).enabled()) {
            log.warn("workflow.encryption.seal-outbox-topic is off: the engine publishes the events of its own topics in"
                    + " the format that versions before 2.60.0 read, without sealing their sensitive variables. Set it to"
                    + " true once every engine runs 2.60.0 or later");
        }
    }
}
