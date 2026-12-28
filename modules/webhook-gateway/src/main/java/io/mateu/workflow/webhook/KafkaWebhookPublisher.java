package io.mateu.workflow.webhook;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Writes the event on the destination's topic as a binary-mode CloudEvent — the attributes as
 * {@code ce_*} headers, the payload as the value, the key as the record key — exactly what the
 * engine's {@code PUBLISH_EVENT} writes and its inbound consumer reads. The send is awaited, so the
 * sender's 2xx means the broker has it. A record larger than Kafka takes is a {@code 413}: it would be refused again.
 */
public class KafkaWebhookPublisher implements WebhookPublisher {

    private static final org.apache.commons.logging.Log log =
            org.apache.commons.logging.LogFactory.getLog(KafkaWebhookPublisher.class);

    private final KafkaTemplate<byte[], byte[]> template;
    private final WebhookDestinationsProperties destinations;
    private final java.time.Duration timeout;

    public KafkaWebhookPublisher(KafkaTemplate<byte[], byte[]> template, WebhookDestinationsProperties destinations,
                                 java.time.Duration timeout) {
        this.template = template;
        this.destinations = destinations;
        this.timeout = timeout;
    }

    @Override
    public void publish(String destination, WebhookEvent event) {
        var topic = destinations.topicOf(destination);
        if (topic == null) {
            throw new WebhookRejectedException(500, "Destination '" + destination + "' has no topic configured"
                    + " (workflow.events.destinations." + destination + ".topic).");
        }
        var deadline = System.nanoTime() + timeout.toNanos();
        try {
            // The send itself waits, for the topic's metadata or for room in the buffer, up to max.block.ms (WebhookKafkaConfig).
            var sent = template.send(record(topic, event));
            sent.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.error("Could not publish webhook event " + event.id() + " on " + topic + ": "
                    + org.springframework.core.NestedExceptionUtils.getMostSpecificCause(e));
            if (tooLarge(e)) {
                throw new WebhookRejectedException(413, "The event is too large; redelivering it unchanged will not help.");
            }
            throw new WebhookRejectedException(502, "The event could not be delivered; it may be redelivered.");
        }
    }

    private static boolean tooLarge(Throwable e) {
        for (var cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof RecordTooLargeException) {
                return true;
            }
        }
        return false;
    }

    /** The record for {@code event}, package-private for the tests. */
    static ProducerRecord<byte[], byte[]> record(String topic, WebhookEvent event) {
        var headers = new ArrayList<org.apache.kafka.common.header.Header>();
        headers.add(header("contentType", event.dataContentType() == null ? "application/json" : event.dataContentType()));
        headers.add(header("ce_specversion", "1.0"));
        headers.add(header("ce_id", event.id()));
        headers.add(header("ce_source", event.source()));
        headers.add(header("ce_type", event.type()));
        if (event.subject() != null) {
            headers.add(header("ce_subject", event.subject()));
        }
        if (event.time() != null) {
            headers.add(header("ce_time", event.time()));
        }
        if (event.dataContentType() != null) {
            headers.add(header("ce_datacontenttype", event.dataContentType()));
        }
        if (event.extensions() != null) {
            event.extensions().forEach((name, value) -> headers.add(header("ce_" + name, value)));
        }
        var key = event.key() == null || event.key().isBlank() ? null : event.key().getBytes(StandardCharsets.UTF_8);
        var value = event.data() == null ? new byte[0] : event.data().getBytes(StandardCharsets.UTF_8);
        return new ProducerRecord<>(topic, null, key, value, headers);
    }

    private static RecordHeader header(String name, String value) {
        return new RecordHeader(name, value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8));
    }
}
