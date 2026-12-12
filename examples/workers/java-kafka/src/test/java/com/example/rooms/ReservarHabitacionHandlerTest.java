package com.example.rooms;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.rooms.generated.EventConductorKafkaWorker;
import com.example.rooms.generated.ReservarHabitacionV1Binding;
import com.example.rooms.generated.ReservarHabitacionV1Task;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

/** The worker on the Kafka protocol, with kafka-clients' mock consumer and producer: no broker needed. */
class ReservarHabitacionHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOPIC = ReservarHabitacionV1Task.TOPIC;
    private static final Map<String, String> VARIABLES = Map.of(
            "roomType", "DOUBLE", "checkIn", "2027-05-01", "checkOut", "2027-05-04", "guests", "2");
    private final TopicPartition partition = new TopicPartition(TOPIC, 0);
    private final MockConsumer<String, String> consumer = new MockConsumer<>("earliest");
    private final AtomicInteger runs = new AtomicInteger();

    @Test
    void serves_the_task_and_replies_upstream_keyed_by_process() {
        var producer = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
        var worker = worker(producer);
        deliver(0, "exec-1", 1);

        worker.pollOnce(Duration.ofMillis(10));

        assertThat(producer.history()).singleElement().satisfies(reply -> {
            assertThat(reply.topic()).isEqualTo("upstream");
            assertThat(reply.key()).isEqualTo("process-1");
            assertThat(reply.value()).contains("\"type\":\"task-status-changed\"", "\"status\":\"COMPLETED\"",
                    "\"attempt\":1",
                                "{\"name\":\"nights\",\"value\":\"3\"}");
        });
        assertThat(consumer.committed(java.util.Set.of(partition)).get(partition).offset()).isEqualTo(1);
    }

    @Test
    void a_business_error_is_reported_with_its_reason_and_not_retried() {
        var producer = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
        var worker = worker(producer);
        deliver(0, "exec-2", 1, Map.of("roomType", "STANDARD", "checkIn", "2027-05-01", "checkOut", "2027-05-02", "guests", "5"));

        worker.pollOnce(Duration.ofMillis(10));

        assertThat(producer.history()).hasSize(2);
        assertThat(producer.history().get(0).value()).contains("\"type\":\"task-log-emitted\"", "TOO_MANY_GUESTS: STANDARD takes at most 2");
        assertThat(producer.history().get(1).value()).contains("\"status\":\"ERROR\"", "\"nonRetryable\":true");
    }

    @Test
    void a_redelivered_task_gets_the_same_reply_without_running_again() {
        var producer = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
        var worker = worker(producer);
        deliver(0, "exec-1", 1);
        deliver(1, "exec-1", 1);

        worker.pollOnce(Duration.ofMillis(10));

        assertThat(runs).hasValue(1);
        assertThat(producer.history()).hasSize(2);
        assertThat(producer.history().get(1).value()).isEqualTo(producer.history().get(0).value());
    }

    @Test
    void a_reply_the_broker_refuses_leaves_the_task_uncommitted() {
        var producer = new MockProducer<>(false, null, new StringSerializer(), new StringSerializer());
        var refuser = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                if (!producer.errorNext(new org.apache.kafka.common.errors.TimeoutException("broker down"))) {
                    Thread.onSpinWait();
                }
            }
        });
        refuser.start();
        try {
            var worker = worker(producer);
            deliver(0, "exec-1", 1);

            worker.pollOnce(Duration.ofMillis(10));

            assertThat(consumer.committed(java.util.Set.of(partition)).get(partition)).isNull();
            assertThat(consumer.position(partition)).isZero();
        } finally {
            refuser.interrupt();
        }
    }

    private EventConductorKafkaWorker worker(MockProducer<String, String> producer) {
        var handler = new ReservarHabitacionHandler();
        consumer.assign(List.of(partition));
        consumer.updateBeginningOffsets(Map.of(partition, 0L));
        return new EventConductorKafkaWorker(consumer, producer, TOPIC, "upstream", ReservarHabitacionV1Task.ID, ReservarHabitacionV1Task.VERSION,
                variables -> {
                    runs.incrementAndGet();
                    return ReservarHabitacionV1Binding.serve(handler, variables);
                });
    }

    /** A task-execution-requested as the engine publishes it, with the variables as strings. */
    private void deliver(long offset, String executionId, int attempt) {
        deliver(offset, executionId, attempt, VARIABLES);
    }

    private void deliver(long offset, String executionId, int attempt, Map<String, String> values) {
        var event = JSON.createObjectNode()
                .put("type", "task-execution-requested")
                .put("taskExecutionId", executionId)
                .put("processId", "process-1")
                .put("stepId", "step")
                .put("taskId", ReservarHabitacionV1Task.ID + "@" + ReservarHabitacionV1Task.VERSION)
                .put("attempt", attempt);
        var variables = event.putArray("variables");
        values.forEach((name, value) -> variables.addObject().put("name", name).put("value", value));
        consumer.addRecord(new ConsumerRecord<>(TOPIC, 0, offset, "process-1", event.toString()));
    }
}
