package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.out.CommandPublisher;
import io.mateu.workflow.application.out.ProcessIndexRepository;
import io.mateu.workflow.application.readmodel.ProcessIndexRow;
import io.mateu.workflow.ddd.DomainEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.stereotype.Service;

/**
 * Sends a targeted command to the owning shard's {@code upstream-<shardId>} topic. The shard is
 * resolved from the process-index by the command's process id (its {@link DomainEvent#partitionKey()}),
 * and the same key rides the message so the shard's consumer group hands it to the pod that owns the
 * process — the ownership guarantee, extended across shards.
 *
 * <p>When the index does not know the process (one just created, or the read model off), it goes to this shard's own
 * {@code upstream} if the process is here. If it is not, nobody can say where it is and the command is refused to
 * whoever gives it: sent here, it would only end in this shard's dead-letter topic, where nobody who has the process
 * looks.
 */
@Service
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@RequiredArgsConstructor
public class KafkaCommandPublisher implements CommandPublisher {

    private final StreamOperations streamBridge;
    private final io.mateu.workflow.application.out.WorkflowTracing workflowTracing;
    private final ProcessIndexRepository processIndexRepository;
    /** Seals the sensitive variables a command carries before it reaches the broker. */
    private final io.mateu.workflow.application.services.VariableProtection protection;

    @Override
    public void publish(DomainEvent command) {
        var processId = command.partitionKey();
        var shardId = processId == null ? null
                : processIndexRepository.findByProcessId(processId).map(ProcessIndexRow::shardId).orElse(null);
        if ((shardId == null || shardId.isBlank()) && processId != null && !isHere(processId)) {
            throw new io.mateu.workflow.application.services.ProcessOperationsService.ProcessNotFoundException("Process '"
                    + processId + "' is not on this shard, and the process index does not say which one has it. If it was"
                    + " created just now, try again in a moment; without the index (workflow.projection.enabled), ask"
                    + " the shard that has it.");
        }
        var binding = (shardId == null || shardId.isBlank()) ? "upstream" : "upstream-" + shardId;
        PartitionedEvents.send(streamBridge, binding, VariableProtectionSupport.seal(protection, command), workflowTracing.currentTraceContext(), signing());
    }

    /** A provider: the repository reaches back into the publishers. Absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.out.ProcessRepository> processes;

    private boolean isHere(String processId) {
        var repository = processes == null ? null : processes.getIfAvailable();
        if (repository == null) {
            return true;
        }
        try {
            return repository.findById(processId).isPresent();
        } catch (io.mateu.workflow.crypto.VariableDecryptionException e) {
            return true;    // here, and its values cannot be opened now
        }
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
