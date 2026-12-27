package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.out.DeadLetterPublisher;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.ddd.DomainEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Service;

/**
 * Parks an unprocessable event on the dead-letter topic.
 *
 * <p>The payload is the original event, untouched: replaying a dead letter is republishing it on
 * the destination its {@code x-dead-letter-source} header names, once whatever made it fail has
 * been dealt with. Everything about the failure travels in headers so the body stays replayable.
 *
 * <p>It keeps the process partition key, so a replayed event still reaches the pod that owns its
 * process, and so a burst of dead letters from one broken process stays on one partition instead
 * of spreading across all of them.
 */
@Service
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@Slf4j
public class KafkaDeadLetterPublisher implements DeadLetterPublisher {

    static final String BINDING = "deadLetter";

    final StreamOperations streamBridge;
    final WorkflowMetrics workflowMetrics;
    /** A parked event keeps its sensitive values sealed, and the log line never prints them. */
    final io.mateu.workflow.application.services.VariableProtection protection;

    public KafkaDeadLetterPublisher(StreamOperations streamBridge, WorkflowMetrics workflowMetrics) {
        this(streamBridge, workflowMetrics, io.mateu.workflow.application.services.VariableProtection.none());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public KafkaDeadLetterPublisher(StreamOperations streamBridge, WorkflowMetrics workflowMetrics,
                                    io.mateu.workflow.application.services.VariableProtection protection) {
        this.streamBridge = streamBridge;
        this.workflowMetrics = workflowMetrics;
        this.protection = protection;
    }

    @Override
    public void park(DomainEvent event, Throwable cause, String source) {
        // Its type and process first, then as much of it as a log line can take: the whole is on the topic.
        log.error("Parking unprocessable {} of process {} from {} on the dead-letter topic: {}",
                event.getClass().getSimpleName(), event.partitionKey(), source,
                io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase
                        .abbreviated(protection.describe(event)), cause);
        event = protection.sealEventAsReceived(event);
        workflowMetrics.eventDeadLettered(source);
        var message = MessageBuilder.withPayload(event)
                .setHeader("x-dead-letter-source", source)
                .setHeader("x-dead-letter-reason", cause.getClass().getName())
                .setHeader("x-dead-letter-message", String.valueOf(cause.getMessage()))
                .setHeader("x-dead-letter-process", String.valueOf(event.partitionKey()));
        var key = event.partitionKey();
        if (key != null && !key.isBlank()) {
            message.setHeader(org.springframework.kafka.support.KafkaHeaders.KEY,
                    key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        var process = String.valueOf(event.partitionKey());
        var type = event.getClass().getName();
        send(message.build(), source, () -> outline(source, cause, process, "an event of type " + type));
    }

    /**
     * Sends a dead letter, and an outline of it when the broker will not take the whole: a record that arrived
     * compressed can be too large to be written again. Refusing to commit it would stop its partition for good,
     * and the original is still on the topic it came from for as long as that keeps it.
     */
    private void send(org.springframework.messaging.Message<?> message, String source,
                      java.util.function.Supplier<org.springframework.messaging.Message<?>> outline) {
        try {
            sent(streamBridge.send(BINDING, message), source);
        } catch (RuntimeException e) {
            if (!io.mateu.workflow.kafka.PermanentSendFailures.isPermanent(e)) {
                throw e;
            }
            log.error("A dead letter from {} is too large for the '{}' binding; parking an outline of it without its"
                    + " payload. The original is only on the topic it arrived on", source, BINDING, e);
            sent(streamBridge.send(BINDING, outline.get()), source);
        }
    }

    private static org.springframework.messaging.Message<?> outline(String source, Throwable cause, String process, String what) {
        var text = what + " from " + source + ", too large to be kept here; process " + process;
        return MessageBuilder.withPayload(text.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .setHeader(org.springframework.messaging.MessageHeaders.CONTENT_TYPE,
                        org.springframework.util.MimeTypeUtils.APPLICATION_OCTET_STREAM_VALUE)
                .setHeader("x-dead-letter-source", source)
                .setHeader("x-dead-letter-reason", cause == null ? "unreadable" : cause.getClass().getName())
                .setHeader("x-dead-letter-message", cut(cause == null ? null : cause.getMessage()))
                .setHeader("x-dead-letter-process", process)
                .setHeader("x-dead-letter-truncated", "true")
                .build();
    }

    private static String cut(String message) {
        var text = String.valueOf(message);
        return text.length() <= 2_000 ? text : text.substring(0, 2_000) + "…";
    }

    /**
     * A refused dead letter is an exception, not a shrug: the caller swallows the original failure
     * because it believes the event is parked, so if the broker did not take it the only copy left is
     * the uncommitted record — and that is kept only if this throws.
     */
    private static void sent(boolean accepted, String source) {
        if (!accepted) {
            throw new IllegalStateException("The broker did not accept a dead letter from " + source
                    + " on the '" + BINDING + "' binding; the record stays uncommitted and will be redelivered");
        }
    }

    /**
     * The same topic, and deliberately so: a dead letter is a dead letter whether the engine could
     * not read it or could not act on it, and one place to look is worth more than a taxonomy. The
     * payload is the original bytes, republishable as they are; the headers say what went wrong, and
     * carry no process key because a payload nobody could parse has no process to belong to.
     */
    @Override
    public void parkUnreadable(byte[] payload, Throwable cause, String source) {
        log.error("Parking an unreadable record from {} on the dead-letter topic ({} bytes)",
                source, payload.length, cause);
        workflowMetrics.eventDeadLettered(source);
        send(MessageBuilder.withPayload(payload)
                // Octet stream, or the JSON converter would re-encode bytes it has every right to
                // treat as a value — and a dead letter that has been base64'd is not replayable.
                .setHeader(org.springframework.messaging.MessageHeaders.CONTENT_TYPE,
                        org.springframework.util.MimeTypeUtils.APPLICATION_OCTET_STREAM_VALUE)
                .setHeader("x-dead-letter-source", source)
                .setHeader("x-dead-letter-reason", cause == null
                        ? "unreadable" : cause.getClass().getName())
                .setHeader("x-dead-letter-message", cause == null
                        ? "the record could not be converted to an event" : String.valueOf(cause.getMessage()))
                .setHeader("x-dead-letter-unreadable", "true")
                .build(), source, () -> outline(source, cause, "unknown", "an unreadable record of " + payload.length + " bytes"));
    }
}
