package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.out.IngressPublisher;
import io.mateu.workflow.ddd.DomainEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.stereotype.Service;

/**
 * Sends a new process's creation to the chosen shard's {@code upstream-<shardId>} topic, keyed by the
 * event's partition key (the business key) so the shard's consumer group hands it to one pod.
 */
@Service
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@RequiredArgsConstructor
public class KafkaIngressPublisher implements IngressPublisher {

    private final StreamOperations streamBridge;
    private final io.mateu.workflow.application.out.WorkflowTracing workflowTracing;
    /** Seals the sensitive variables an event carries before it reaches the broker. */
    private final io.mateu.workflow.application.services.VariableProtection protection;

    @Override
    public void publishToShard(DomainEvent event, String shardId) {
        var binding = (shardId == null || shardId.isBlank()) ? "upstream" : "upstream-" + shardId;
        PartitionedEvents.send(streamBridge, binding, VariableProtectionSupport.seal(protection, event), workflowTracing.currentTraceContext(), signing());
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
