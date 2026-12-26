package io.mateu.workflowdist;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflowdist.support.DistInfra;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.*;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A client sends, compressed, a creation with one variable over the engine's limit (1 MiB). The broker takes it (its
 * limit is on the compressed batch). The engine refuses it: UpstreamInputGuard promises it is parked «and the
 * partition is not stalled behind it».
 */
@TestMethodOrder(MethodOrderer.MethodName.class)
class OversizedDeadLetterIsOutlinedTest extends OversizedRecordsSupport {

    static ConfigurableApplicationContext pod;

    @BeforeAll
    static void start() {
        DistInfra.ensureWorkerStarted();
        pod = DistInfra.startOrchestrator(Map.of());
    }

    @AfterAll
    static void stop() {
        pod.close();
    }

    private void refusedThenHealthy(String prefix, ProcessCreationRequested refused) throws Exception {
        try (var producer = producer(Map.of("compression.type", "gzip", "max.request.size", 10_000_000))) {
            producer.send(new ProducerRecord<>("upstream", 0, null, json(refused))).get();
            for (int i = 0; i < 6; i++) {
                producer.send(new ProducerRecord<>("upstream", i % 2, null,
                        json(new ProcessCreationRequested("dist-sequential-3", prefix + i, List.of())))).get();
            }
        }
        var keys = IntStream.range(0, 6).mapToObj(i -> prefix + i).toList();
        var statuses = statusesAfterWaiting(keys, PATIENCE);
        System.out.println("[oversized] " + statuses);
        assertThat(statuses.values()).as("processes requested after the refused one: %s", statuses).containsOnly("COMPLETED");
    }

    @Test
    void a_control_aSmallRefusedCreationIsParkedAndTheRestGoOn() throws Exception {
        refusedThenHealthy("case-a04-ctl-", new ProcessCreationRequested("dist-sequential-3", "k".repeat(300), List.of()));
        assertThat(deadLetters()).anyMatch(d -> d.contains("k".repeat(300)));
    }

    @Test
    void b_aBigRefusedCreationIsParkedAndTheRestGoOn() throws Exception {
        refusedThenHealthy("case-a04-big-", new ProcessCreationRequested("dist-sequential-3", "case-a04-refused",
                List.of(new Variable("scan", "x".repeat(1_500_000)))));
    }
}
