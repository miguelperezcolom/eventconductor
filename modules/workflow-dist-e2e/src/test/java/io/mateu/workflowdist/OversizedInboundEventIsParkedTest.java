package io.mateu.workflowdist;

import io.mateu.workflowdist.support.DistInfra;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.*;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A domain event the broker took (compressed) and whose start request, with two documents within the engine's limits,
 * does not fit in a record. The events behind it on the same partition must still start their processes.
 */
@TestMethodOrder(MethodOrderer.MethodName.class)
class OversizedInboundEventIsParkedTest extends OversizedRecordsSupport {

    static final String TOPIC = "oversized-claims-events";
    static ConfigurableApplicationContext pod;

    @BeforeAll
    static void start() throws Exception {
        DistInfra.ensureStarted();
        DistInfra.createTopics(List.of(TOPIC));
        pod = DistInfra.startOrchestrator(Map.of("workflow.events.destinations.oversized-claims.topic", TOPIC,
                "workflow.events.consumer.auto-offset-reset", "earliest"));
        importDefinitions(pod, "oversized-trigger");
    }

    @AfterAll
    static void stop() {
        pod.close();
    }

    private static void event(String id, int size) throws Exception {
        try (var producer = producer(Map.of("compression.type", "gzip", "max.request.size", 10_000_000))) {
            var record = new ProducerRecord<>(TOPIC, "same-partition",
                    "{\"id\":\"" + id + "\",\"front\":\"" + "f".repeat(size) + "\",\"back\":\"" + "b".repeat(size) + "\"}");
            Map.of("ce_specversion", "1.0", "ce_id", id, "ce_source", "oversized/test", "ce_type", "com.acme.claim.filed",
                    "contentType", "application/json").forEach((k, v) ->
                    record.headers().add(k, v.getBytes(StandardCharsets.UTF_8)));
            producer.send(record).get();
        }
    }

    private void smallOnesStart(String prefix) throws Exception {
        for (int i = 0; i < 4; i++) {
            event(prefix + i, 10);
        }
        var statuses = statusesAfterWaiting(IntStream.range(0, 4).mapToObj(i -> "case-a10-" + prefix + i).toList(), PATIENCE);
        System.out.println("[oversized] " + statuses + " big=" + processStatus("case-a10-big"));
        assertThat(statuses.values()).as("%s", statuses).containsOnly("COMPLETED");
    }

    @Test
    void a_control_smallEvents() throws Exception {
        smallOnesStart("before-");
    }

    @Test
    void b_afterABigOne() throws Exception {
        event("big", 700_000);
        smallOnesStart("after-");
    }
}
