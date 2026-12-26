package io.mateu.workflowdist;

import io.mateu.workflowdist.support.DistInfra;
import org.junit.jupiter.api.*;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One definition whose ACTION names a topic Kafka does not accept (a space in it) and that the import accepted.
 * Promise (reliability.md, kafka-topics.md): a failure that will fail the same way forever is parked, and it does
 * not stall the partition for the processes behind it.
 */
@TestMethodOrder(MethodOrderer.MethodName.class)
class InvalidTopicFailsItsStepTest extends OversizedRecordsSupport {

    static ConfigurableApplicationContext pod;

    @BeforeAll
    static void start() throws Exception {
        DistInfra.ensureWorkerStarted();
        pod = DistInfra.startOrchestrator(Map.of());
        importDefinitions(pod, "oversized-bad-topic");
    }

    @AfterAll
    static void stop() {
        pod.close();
    }

    @Test
    void a_control_healthyProcessesComplete() {
        var keys = IntStream.range(0, 24).mapToObj(i -> "case-a01-before-" + i).toList();
        keys.forEach(k -> createProcess("dist-sequential-3", k));
        assertThat(statusesAfterWaiting(keys, PATIENCE).values()).containsOnly("COMPLETED");
    }

    @Test
    void b_oneProcessWithAnInvalidTopicDoesNotStopTheOthers() {
        createProcess("oversized-bad-topic", "case-a01-bad");
        org.awaitility.Awaitility.await().atMost(PATIENCE).until(() -> processStatus("case-a01-bad").isPresent());
        var keys = IntStream.range(0, 24).mapToObj(i -> "case-a01-after-" + i).toList();
        keys.forEach(k -> createProcess("dist-sequential-3", k));
        var statuses = statusesAfterWaiting(keys, PATIENCE);
        System.out.println("[oversized] bad process: " + processStatus("case-a01-bad") + " " + stepStatuses("case-a01-bad"));
        System.out.println("[oversized] others: " + statuses);
        assertThat(statuses.values()).as("healthy processes, 120 s after the bad one: %s", statuses).containsOnly("COMPLETED");
    }
}
