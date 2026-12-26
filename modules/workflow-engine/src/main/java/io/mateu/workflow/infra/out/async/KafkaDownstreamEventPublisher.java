package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.ddd.DomainEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.stereotype.Service;

/**
 * Sends a task to the destination its step names.
 *
 * <p>A step's {@code topic} is the binding this sends on, and a step that names none goes to
 * {@code downstream} — the single destination everything used to go to, and the one the engine
 * contributes a binding for. A topic that has no binding of its own is a dynamic destination:
 * Spring Cloud Stream creates it on first use, so a definition can name a worker pool without the
 * application declaring anything, and it inherits the producer defaults (including
 * {@code sync=true}, without which the accepted/refused answer {@link PartitionedEvents} checks
 * would be meaningless).
 */
@Service
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@RequiredArgsConstructor
public class KafkaDownstreamEventPublisher implements DownstreamEventPublisher {

    private final StreamOperations streamBridge;
    private final io.mateu.workflow.application.out.WorkflowTracing workflowTracing;
    /** Seals the sensitive variables an event carries before it reaches the broker or an HTTP worker's queue. */
    private final io.mateu.workflow.application.services.VariableProtection protection;

    /** Workers over HTTP: asked first, takes the tasks of the topics served over HTTP. */
    private org.springframework.beans.factory.ObjectProvider<HttpWorkerRouter> httpWorkers;

    @org.springframework.beans.factory.annotation.Autowired
    void httpWorkers(org.springframework.beans.factory.ObjectProvider<HttpWorkerRouter> httpWorkers) {
        this.httpWorkers = httpWorkers;
    }

    /** Stamps every task with who its process runs for (see ProcessInitiators). Optional: absent, tasks go without. */
    private org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.ProcessInitiators> initiators;

    @org.springframework.beans.factory.annotation.Autowired
    void initiators(org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.ProcessInitiators> initiators) {
        this.initiators = initiators;
    }

    private DomainEvent stamped(DomainEvent event) {
        var found = initiators == null ? null : initiators.getIfAvailable();
        return found == null ? event : found.stamp(event);
    }

    @Override
    public void publish(DomainEvent event, String topic) {
        event = stamped(event);
        // Sealed once: a Kafka worker and an HTTP worker are outside the engine alike.
        event = VariableProtectionSupport.seal(protection, event);
        if (HttpWorkerRouter.taken(httpWorkers, event, topic)) {
            return;
        }
        var binding = DownstreamEventPublisher.destinationFor(topic);
        var topicName = topicOf(binding);
        if (!io.mateu.workflow.kafka.PermanentSendFailures.isTopicName(topicName)) {
            if (!(event instanceof io.mateu.workflow.dtos.events.integration.TaskExecutionRequested)) {
                return; // a cancellation: no worker can be listening there
            }
            throw new io.mateu.workflow.kafka.PermanentSendFailures.InvalidDestinationException(topicName);
        }
        var task = asserted(event, topic);
        try {
            io.mateu.workflow.kafka.TopicReach.send(reach, binding, () ->
                    PartitionedEvents.send(streamBridge, binding, task, workflowTracing.currentTraceContext()));
        } catch (io.mateu.workflow.kafka.PermanentSendFailures.UnreachableTopicException e) {
            if (task instanceof io.mateu.workflow.dtos.events.integration.TaskExecutionRequested) {
                throw e;
            }
            // A cancellation, as above.
        }
    }

    /** Whether a step's topic is there and may be written to; absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.kafka.TopicReach reach;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.core.env.Environment environment;

    /**
     * The topic a binding sends to. Its name is checked before the send: only the first one says what is wrong with
     * it. After that the binding exists without a producer, and every later send fails like one to a broker that is away.
     */
    private String topicOf(String binding) {
        var destination = environment == null ? null
                : environment.getProperty("spring.cloud.stream.bindings.[" + binding + "].destination",
                        environment.getProperty("spring.cloud.stream.bindings." + binding + ".destination"));
        return destination == null || destination.isBlank() ? binding : destination;
    }

    /** Signs every task last, after its initiator is stamped and its variables sealed (see TaskAssertions). */
    private org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.infra.security.TaskAssertions> taskAssertions;

    @org.springframework.beans.factory.annotation.Autowired
    void taskAssertions(org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.infra.security.TaskAssertions> assertions) {
        this.taskAssertions = assertions;
    }

    private DomainEvent asserted(DomainEvent event, String topic) {
        var found = taskAssertions == null ? null : taskAssertions.getIfAvailable();
        return found == null ? event : found.sign(event, topic);
    }

}
