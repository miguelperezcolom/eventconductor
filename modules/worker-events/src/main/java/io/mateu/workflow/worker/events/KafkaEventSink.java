package io.mateu.workflow.worker.events;

import io.mateu.workflow.dtos.events.integration.ExternalEventRequested;
import io.mateu.workflow.events.CloudEventMessages;
import io.mateu.workflow.kafka.PermanentSendFailures;
import io.mateu.workflow.kafka.TopicReach;
import io.mateu.workflow.worker.api.TaskFailure;
import org.springframework.cloud.stream.function.StreamOperations;

/**
 * Kafka mode: sends the event to its destination's topic as a CloudEvent ({@link CloudEventMessages}),
 * keyed, synchronously, with the trace headers of the task — a refused send fails the task, and the step's retries send it again.
 */
public class KafkaEventSink implements EventSink {

    private final StreamOperations streamBridge;
    private final EventsWorkerProperties properties;

    /** Whether a destination's topic is there and may be written to; null sends without asking. */
    private final TopicReach reach;

    public KafkaEventSink(StreamOperations streamBridge, EventsWorkerProperties properties) {
        this(streamBridge, properties, null);
    }

    public KafkaEventSink(StreamOperations streamBridge, EventsWorkerProperties properties, TopicReach reach) {
        this.reach = reach;
        this.streamBridge = streamBridge;
        this.properties = properties;
    }

    @Override
    public void send(ExternalEventRequested event, io.mateu.workflow.dtos.TraceContext trace) {
        var destination = properties.getDestinations().get(event.destination());
        if (destination == null || destination.getTopic() == null || destination.getTopic().isBlank()) {
            // The engine checked it when the step started, so only this worker's configuration differing
            // from the engine's lands here — which no retry fixes.
            throw new TaskFailure("EVENT_DESTINATION", "destination '" + event.destination()
                    + "' has no topic configured (workflow.events.destinations." + event.destination() + ".topic)", false);
        }
        var message = CloudEventMessages.messageFor(event,
                CloudEventMessages.formatOf(event, destination.getFormat()));
        if (trace != null) {
            // The process's trace goes on with the event, as on every record the engine sends.
            var traced = org.springframework.messaging.support.MessageBuilder.fromMessage(message);
            trace.toHeaders().forEach((name, value) ->
                    traced.setHeader(name, value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            message = traced.build();
        }
        var record = message;
        try {
            TopicReach.sendWaiting(reach, destination.getTopic(), () -> {
                if (!streamBridge.send(destination.getTopic(), record)) {
                    throw new TaskFailure("EVENT_IO", "the broker refused the event for topic '" + destination.getTopic() + "'", true);
                }
            });
        } catch (PermanentSendFailures.UnreachableTopicException e) {
            throw new TaskFailure("EVENT_DESTINATION", "destination '" + event.destination() + "': " + e.getMessage(), false);
        } catch (RuntimeException e) {
            var reason = PermanentSendFailures.reason(e);
            if (e instanceof TaskFailure || reason == null) {
                throw e;
            }
            // Larger than the topic takes, however often it is sent.
            throw new TaskFailure("EVENT_REFUSED", "the broker will not take the event for topic '"
                    + destination.getTopic() + "': " + reason, false);
        }
    }
}
