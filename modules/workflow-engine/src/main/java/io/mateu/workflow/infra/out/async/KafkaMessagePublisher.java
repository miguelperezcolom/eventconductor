package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.out.MessagePublisher;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.stereotype.Service;

/**
 * Sends a {@link MessageReceived} to the shared {@code messages} topic. Unkeyed on purpose: every
 * shard consumes all partitions of this topic (each shard is its own consumer group), so any
 * partition reaches every shard, and the owning shard is the one that correlates it.
 */
@Service
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@RequiredArgsConstructor
public class KafkaMessagePublisher implements MessagePublisher {

    private final StreamOperations streamBridge;
    private final io.mateu.workflow.application.out.WorkflowTracing workflowTracing;
    /** Seals the sensitive variables a message carries before it reaches the broker. */
    private final io.mateu.workflow.application.services.VariableProtection protection;

    @Override
    public void publish(MessageReceived message) {
        PartitionedEvents.send(streamBridge, "messages", VariableProtectionSupport.seal(protection, message), workflowTracing.currentTraceContext(), signing());
    }

    /** Signs what goes to the engine's command topics, when workflow.security.signing.enabled (see PartitionedEvents). */
    private org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.infra.security.EngineSigning> signingInstaller;

    @org.springframework.beans.factory.annotation.Autowired
    void signingInstaller(org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.infra.security.EngineSigning> installer) {
        this.signingInstaller = installer;
    }

    private io.mateu.workflow.security.signing.ProducerSigning signing() {
        var installer = signingInstaller == null ? null : signingInstaller.getIfAvailable();
        return installer == null ? null : installer.signing();
    }
}
