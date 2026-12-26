package io.mateu.workflow.kafka;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Asks for a topic as a producer does, with a producer of its own that waits a second rather than a minute. As a
 * producer, and not through the admin API, because the question then has the producer's rights and its effect: a
 * broker that creates topics on demand creates this one.
 */
final class ProducerTopicProbe implements TopicReach.Probe {

    private static final Logger log = LoggerFactory.getLogger(ProducerTopicProbe.class);
    private static final int WAIT_MS = 1000;

    private final Map<String, Object> settings;
    private KafkaProducer<byte[], byte[]> producer;
    private boolean closed;

    ProducerTopicProbe(Map<String, Object> producerSettings) {
        settings = new HashMap<>(producerSettings);
        settings.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, WAIT_MS);
        settings.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        settings.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        settings.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, false);
        settings.remove(ProducerConfig.TRANSACTIONAL_ID_CONFIG);
        settings.remove(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG);
        // The least it takes: a producer goes on asking for a topic, and warning, until it forgets it.
        settings.put(ProducerConfig.METADATA_MAX_IDLE_CONFIG, 5000);
        settings.put(ProducerConfig.CLIENT_ID_CONFIG, "eventconductor-topic-probe");
    }

    @Override
    public String apply(String topic) {
        KafkaProducer<byte[], byte[]> asking;
        try {
            asking = producer();
        } catch (RuntimeException e) {
            log.warn("Cannot ask the brokers whether topic '{}' exists; sending to it without asking", topic, e);
            return null;
        }
        if (asking == null) {
            return null;
        }
        try {
            asking.partitionsFor(topic);
            return null;
        } catch (TopicAuthorizationException e) {
            return "this application is not authorized to use it";
        } catch (RuntimeException e) {
            // Only what a broker answered: a wait that ended with no answer has no such cause.
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof UnknownTopicOrPartitionException) {
                    return "it does not exist and nothing creates it";
                }
            }
            return null;
        }
    }

    private synchronized KafkaProducer<byte[], byte[]> producer() {
        if (producer == null && !closed) {
            producer = new KafkaProducer<>(settings);
        }
        return producer;
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (producer != null) {
            producer.close(Duration.ZERO);
            producer = null;
        }
    }
}
