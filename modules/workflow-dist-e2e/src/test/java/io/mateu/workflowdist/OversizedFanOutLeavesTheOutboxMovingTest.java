package io.mateu.workflowdist;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflowdist.support.DistInfra;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One process fans out over more items than the relay claims at once while carrying documents that do not fit in a record. Its rows cannot be
 * sent; the outbox must go on sending everybody else's.
 */
@TestMethodOrder(MethodOrderer.MethodName.class)
class OversizedFanOutLeavesTheOutboxMovingTest extends OversizedRecordsSupport {

    /** The relay's batch: small, so the fan-out fills it without a hundred copies of the documents to read back. */
    private static final int BATCH = 5;

    static ConfigurableApplicationContext pod;

    @BeforeAll
    static void start() throws Exception {
        DistInfra.ensureWorkerStarted();
        pod = DistInfra.startOrchestrator(Map.of("workflow.outbox.batch-size", BATCH));
        importDefinitions(pod, "oversized-fan");
    }

    @AfterAll
    static void stop() {
        pod.close();
    }

    private void fan(String key, int size) {
        var items = IntStream.range(0, 12).mapToObj(String::valueOf).collect(Collectors.joining(",", "[", "]"));
        for (var step : java.util.List.of("l1", "l2")) {
            io.mateu.workflowdist.support.WorkerStub.on("oversized-fan", step, (request, n) ->
                    io.mateu.workflowdist.support.WorkerStub.sendStatus(request.taskExecutionId(),
                            io.mateu.workflow.dtos.events.integration.TaskStatus.COMPLETED,
                            java.util.List.of(new Variable("doc-" + step, "x".repeat(size))), request.processId()));
        }
        createProcess("oversized-fan", key, new Variable("items", items));
    }

    @Test
    void a_control_smallFanOutAndOthers() {
        fan("case-a03-small", 1_000);
        var keys = IntStream.range(0, 6).mapToObj(i -> "case-a03-before-" + i).toList();
        keys.forEach(k -> createProcess("dist-sequential-3", k));
        assertThat(statusesAfterWaiting(keys, PATIENCE).values()).containsOnly("COMPLETED");
        awaitProcessCompleted("case-a03-small");
    }

    @Test
    void b_othersGoOn() {
        fan("case-a03-big", 600_000);
        Awaitility.await().atMost(PATIENCE).until(() -> stepStatuses("case-a03-big").containsKey("each")
                && !"CREATED".equals(stepStatuses("case-a03-big").get("each")));
        var keys = IntStream.range(0, 6).mapToObj(i -> "case-a03-after-" + i).toList();
        keys.forEach(k -> createProcess("dist-sequential-3", k));
        var statuses = statusesAfterWaiting(keys, PATIENCE);
        System.out.println("[oversized] big: " + processStatus("case-a03-big") + " pending=" + pendingOutboxMessages() + " others=" + statuses);
        assertThat(statuses.values()).as("others: %s, pending %s", statuses, pendingOutboxMessages()).containsOnly("COMPLETED");
    }
}
