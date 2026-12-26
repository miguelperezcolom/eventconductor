package io.mateu.workflow.application.usecases.correlatemessage;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.EventReceiptRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.EventReceipt;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.domain.services.InboundEvents;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.application.usecases.correlatemessage.completemessagestep.CompleteMessageStepCommand;
import io.mateu.workflow.application.usecases.correlatemessage.completemessagestep.CompleteMessageStepHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * Correlates an incoming {@code MessageReceived} against WAIT_FOR_MESSAGE steps waiting for
 * it. A step matches when it is PENDING on the same messageName and its correlation key (from
 * the step's correlationExpression; businessKey only for pre-rename persisted steps) equals the
 * message's. Both are materialised on the step execution and kept current as the process
 * changes, so this is an indexed lookup rather than a walk over every step waiting anywhere in
 * the engine — with many processes parked on the same message name, that walk was the cost of
 * every single message.
 *
 * <p>Matches are completed by {@link CompleteMessageStepHandler} under the process lock, which
 * re-evaluates the correlation from the live process before acting: this query is the filter,
 * that check is the decision. A message that matches no waiting step is ignored (logged) — unless a
 * deployed WAIT_FOR_MESSAGE on its name declares a {@code buffer}: then it is kept (see
 * {@link io.mateu.workflow.application.services.MessageBuffer}) and the first such step to start
 * waiting for its name and key takes it ({@link #deliverBuffered}).
 *
 * <p>A message made from a domain event (a {@code WAIT_FOR_MESSAGE}'s {@code onEvent}) carries the
 * event's origin. Its receipt — what makes a redelivery of the event a duplicate — is written here,
 * once a waiting step actually took the message, not when the event was received: an event that
 * arrived before the step was waiting is dropped without a receipt, so its redelivery (the documented
 * remedy) is correlated again instead of being refused as a duplicate. A redelivery of an event a step
 * already took is dropped here, before it could complete a later wait on the same message and key.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CorrelateMessageUseCase {

    final StepExecutionRepository stepExecutionRepository;
    final CompleteMessageStepHandler completeMessageStepHandler;
    final io.mateu.workflow.application.out.WorkflowTracing workflowTracing;
    final io.mateu.workflow.application.services.ProcessTrace processTrace;
    final io.mateu.workflow.application.services.messagerouting.MessageRoutingMetrics messageRoutingMetrics;
    final io.mateu.workflow.application.services.messagerouting.WaitingMessageFilter waitingMessageFilter;
    final EventReceiptRepository eventReceiptRepository;

    public void handle(CorrelateMessageCommand command) {
        // Layer 3: a broadcast reaches every shard, but the per-shard filter can say — without a
        // query — that no step here is waiting for this pair, so the shard drops it. No false
        // negatives: a pair a step here is waiting for is always in the filter (or the filter is
        // disabled/not-ready and says "maybe"), so this only ever saves the query below.
        if (!waitingMessageFilter.mightBeWaitingFor(command.messageName(), command.correlationKey())) {
            messageRoutingMetrics.correlationQuerySkipped();
            bufferIfDeclared(command);
            return;
        }
        // The query whose S×M cost message routing exists to reduce; counted per shard so the
        // effect is measurable (a routed message reaches only the shard(s) that can match it).
        messageRoutingMetrics.correlationQuery();
        // Correlation is the one piece of engine work that does not know whose process it is until
        // it has done it: a message arrives naming a message and a key, and which step — if any —
        // is waiting for that pair is precisely what the lookup answers. So the lookup itself runs
        // untraced, and each match is traced inside the trace of the process it turned out to
        // belong to. A span around the lookup would be a root of its own with nothing to attach it
        // to, which is what every span in the engine used to be.
        var receiver = "wait:" + command.messageName() + "/" + command.correlationKey();
        var receiptKey = command.origin() == null ? null : InboundEvents.receiptKey(receiver, asEvent(command.origin()));
        if (receiptKey != null && eventReceiptRepository.exists(receiptKey)) {
            log.info("Event {} from {} was already taken by a step waiting for message '{}' with key '{}': ignored",
                    command.origin().id(), command.origin().source(), command.messageName(), command.correlationKey());
            return;
        }
        var waiting = stepExecutionRepository.findWaitingForMessage(command.messageName(), command.correlationKey());
        var matched = receivableBy(command.sender(), waiting, command);
        if (matched.isEmpty()) {
            // Also when somebody else is waiting that this sender may not reach: to it, nobody is, and its own
            // wait may not have started yet.
            bufferIfDeclared(command);
            return;
        }
        deliver(command, matched, receiver, receiptKey);
    }

    private void deliver(CorrelateMessageCommand command, java.util.List<io.mateu.workflow.domain.aggregates.StepExecution> matched,
                         String receiver, String receiptKey) {
        var takenBy = new java.util.concurrent.atomic.AtomicReference<String>();
        matched.forEach(se -> workflowTracing.continuing(
                processTrace.contextFor(se.getProcessId()),
                "eventconductor.correlate-message",
                java.util.Map.of("eventconductor.process.id", String.valueOf(se.getProcessId()),
                        "eventconductor.message.name", String.valueOf(command.messageName())),
                () -> {
                    if (completeMessageStepHandler.handle(new CompleteMessageStepCommand(
                            se.id(), command.messageName(), command.correlationKey(), command.variables()))) {
                        takenBy.compareAndSet(null, String.valueOf(se.getWorkflowDefinitionId()));
                    }
                }));
        if (receiptKey != null && takenBy.get() != null) {
            saveReceipt(command, receiver, receiptKey, takenBy.get());
        }
    }

    private void saveReceipt(CorrelateMessageCommand command, String receiver, String receiptKey, String workflowId) {
        var origin = command.origin();
        eventReceiptRepository.save(new EventReceipt(receiptKey, receiver, EventReceipt.Kind.WAIT,
                origin.destination(), origin.type(), origin.source(), origin.id(), EventReceipt.Outcome.DELIVERED,
                workflowId, null, null, command.messageName(), command.correlationKey(), null, null, EngineClock.instant()));
    }

    /** Message buffering (a WAIT_FOR_MESSAGE {@code buffer}); absent in hand-built instances (tests): nothing is kept. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.MessageBuffer messageBuffer;

    /**
     * A message that found no step waiting: kept when a deployed step waiting for its name declares a buffer,
     * ignored otherwise. Once kept, the waiting steps are looked up again — a step that started waiting between
     * the first lookup and the save would have looked into the buffer before the message was in it, so it is
     * handed the message here. Whichever of the two sides takes it first, the take is atomic: it completes one wait.
     */
    private void bufferIfDeclared(CorrelateMessageCommand command) {
        var ttl = messageBuffer == null ? null : messageBuffer.ttlFor(command.messageName());
        if (ttl == null || command.correlationKey() == null || command.correlationKey().isBlank()) {
            log.warn("Message '{}' with correlation key '{}' matched no waiting step — ignored (no step waiting for"
                    + " it declares a buffer)", command.messageName(), command.correlationKey());
            return;
        }
        messageBuffer.keep(command, ttl);
        log.info("Message '{}' with correlation key '{}' matched no waiting step — kept for {} for a step that"
                + " declares a buffer", command.messageName(), command.correlationKey(), ttl);
        var waitingNow = stepExecutionRepository.findWaitingForMessage(command.messageName(), command.correlationKey());
        if (waitingNow != null) {
            waitingNow.forEach(se -> deliverBuffered(se.id()));
        }
    }

    /**
     * Hands a step that just started waiting (or whose correlation key moved) the newest message kept for it, if
     * it declares a buffer and one arrived within it. True when it took one. Called for every subscription a
     * step announces; a step without a buffer, or a message name nothing buffers, costs no lookup.
     */
    public boolean deliverBuffered(String stepExecutionId) {
        if (messageBuffer == null) {
            return false;
        }
        var found = stepExecutionRepository.findById(stepExecutionId);
        if (found.isEmpty()) {
            return false;
        }
        var stepExecution = found.get();
        var name = stepExecution.getAwaitingMessageName();
        var key = stepExecution.getAwaitingCorrelationKey();
        if (!io.mateu.workflow.domain.aggregates.StepExecutionStatus.PENDING.equals(stepExecution.getStatus())
                || name == null || key == null || messageBuffer.ttlFor(name) == null) {
            return false;
        }
        var step = io.mateu.core.infra.JsonSerializer.pojoFromJson(stepExecution.getStepJson(),
                io.mateu.workflow.domain.aggregates.Step.class);
        var ttl = step == null ? null : step.bufferTtl();
        if (ttl == null) {
            return false;
        }
        // A kept message that turns out to be a redelivery of an event a step already took is dropped, and the
        // next one is looked at; bounded, so a buffer full of duplicates cannot keep this loop going.
        for (int attempt = 0; attempt < 16; attempt++) {
            // The newest one this step may take: what was kept from a sender that may not reach it does not stand
            // in the way, and stays for a wait that sender may reach.
            var taken = messageBuffer.take(name, key, ttl,
                    kept -> !receivableBy(kept.sender(), java.util.List.of(stepExecution), kept).isEmpty());
            if (taken.isEmpty()) {
                return false;
            }
            var message = taken.get().message();
            var receiver = "wait:" + name + "/" + key;
            var receiptKey = message.origin() == null ? null : InboundEvents.receiptKey(receiver, asEvent(message.origin()));
            if (receiptKey != null && eventReceiptRepository.exists(receiptKey)) {
                log.info("Buffered event {} from {} was already taken by a step waiting for message '{}' with key"
                        + " '{}': dropped", message.origin().id(), message.origin().source(), name, key);
                continue;
            }
            var completed = new java.util.concurrent.atomic.AtomicBoolean();
            workflowTracing.continuing(processTrace.contextFor(stepExecution.getProcessId()),
                    "eventconductor.correlate-buffered-message",
                    java.util.Map.of("eventconductor.process.id", String.valueOf(stepExecution.getProcessId()),
                            "eventconductor.message.name", String.valueOf(name)),
                    () -> completed.set(completeMessageStepHandler.handle(new CompleteMessageStepCommand(
                            stepExecution.id(), name, key, message.variables()))));
            if (!completed.get()) {
                // The step moved on (cancelled, timed out, another message won) between the read and the lock:
                // the message stays for the next wait.
                messageBuffer.putBack(taken.get());
                return false;
            }
            log.info("Message '{}' with correlation key '{}', kept since {}, taken by step {} of process {}", name, key,
                    taken.get().stored().receivedAt(), stepExecution.getStepId(), stepExecution.getProcessId());
            if (receiptKey != null) {
                saveReceipt(message, receiver, receiptKey, String.valueOf(stepExecution.getWorkflowDefinitionId()));
            }
            return true;
        }
        return false;
    }

    /** Namespace isolation (workflow.security.namespaces.enabled); absent in hand-built instances (tests): off. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.NamespaceAccess namespaceAccess;

    /**
     * The waiting steps this message may complete: all of them for a message nobody is judged for (the engine's
     * own, one produced to the topic), and for a message a door stamped with its sender only those of processes
     * in a namespace the sender is granted. A correlation key is not a grant: knowing another namespace's
     * business key must not be enough to move its process on. The others are left waiting, as if the message
     * had matched nothing.
     */
    private java.util.List<io.mateu.workflow.domain.aggregates.StepExecution> receivableBy(
            io.mateu.workflow.security.AuthorizationContext sender,
            java.util.List<io.mateu.workflow.domain.aggregates.StepExecution> waiting, CorrelateMessageCommand command) {
        if (sender == null || namespaceAccess == null || !namespaceAccess.policy().enabled()) {
            return waiting;
        }
        // By value: a sender is somebody at a door, never the engine, whatever its subject reads after a hop.
        var judged = new io.mateu.workflow.security.AuthorizationContext(sender.subject(), sender.scopes(), sender.roles());
        return waiting.stream().filter(se -> {
            var allowed = namespaceAccess.mayAccess(se.getWorkflowDefinitionId(), judged);
            if (!allowed) {
                log.warn("Message '{}' with correlation key '{}' not delivered to process {}: its sender '{}' is not"
                                + " granted namespace '{}'", command.messageName(), command.correlationKey(),
                        se.getProcessId(), judged.subject(), namespaceAccess.namespaceOf(se.getWorkflowDefinitionId()));
            }
            return allowed;
        }).toList();
    }

    private static InboundEvent asEvent(MessageReceived.EventOrigin origin) {
        return new InboundEvent(origin.destination(), origin.id(), origin.source(), origin.type(), null, null, null,
                null, null, null);
    }

}
