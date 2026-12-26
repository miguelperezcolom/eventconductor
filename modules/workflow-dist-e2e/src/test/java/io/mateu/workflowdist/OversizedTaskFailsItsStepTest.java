package io.mateu.workflowdist;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.WorkerStub;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A process whose variables, each accepted by the engine's own limits (1 MiB a value, 8 MiB in all), add up to
 * more than one Kafka record takes (max.request.size, 1 MiB by default). It must finish or say it cannot; it may
 * not stay RUNNING for ever with its next task Pending in the outbox.
 */
@TestMethodOrder(MethodOrderer.MethodName.class)
class OversizedTaskFailsItsStepTest extends OversizedRecordsSupport {

    static ConfigurableApplicationContext pod;

    @BeforeAll
    static void start() throws Exception {
        DistInfra.ensureWorkerStarted();
        pod = DistInfra.startOrchestrator(Map.of());
        importDefinitions(pod, "oversized-child");
    }

    @AfterAll
    static void stop() {
        pod.close();
    }

    private void run(String key, int size) {
        // Each step returns only its own document, as a real worker does.
        for (var step : List.of("s1", "s2", "s3")) {
            WorkerStub.on("dist-sequential-3", step, (request, n) ->
                    WorkerStub.sendStatus(request.taskExecutionId(), io.mateu.workflow.dtos.events.integration.TaskStatus.COMPLETED,
                            List.of(new Variable("doc-" + step, "x".repeat(size))), request.processId()));
        }
        createProcess("dist-sequential-3", key);
    }

    @Test
    void a_control_smallDocuments() {
        run("case-a02-small", 200_000);
        awaitProcessCompleted("case-a02-small");
    }

    @Test
    void b_documentsThatAddUpToMoreThanARecord() {
        run("case-a02-big", 600_000);
        try {
            Awaitility.await().atMost(PATIENCE).until(() -> processStatus("case-a02-big")
                    .filter(s -> Set.of("COMPLETED", "ERROR").contains(s)).isPresent());
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            // asserted below
        }
        var pending = DistInfra.jdbc().queryForList("SELECT message_type || ' ' || length(payload) FROM outbox_message_entity"
                + " WHERE status <> 'Sent' AND partition_key = ?", String.class, processId("case-a02-big"));
        System.out.println("[oversized] " + processStatus("case-a02-big") + " " + stepStatuses("case-a02-big") + " unsent=" + pending
                + " dead letters=" + deadLetters().size());
        assertThat(processStatus("case-a02-big")).as("steps %s, unsent outbox rows %s", stepStatuses("case-a02-big"), pending)
                .get().isIn("COMPLETED", "ERROR");
    }

    /** The request for a child process carries the parent's variables too: the step that waits for the child fails. */
    @Test
    void c_aChildThatCannotBeAskedFor() {
        for (var step : List.of("l1", "l2")) {
            WorkerStub.on("oversized-child", step, (request, n) ->
                    WorkerStub.sendStatus(request.taskExecutionId(), io.mateu.workflow.dtos.events.integration.TaskStatus.COMPLETED,
                            List.of(new Variable("doc-" + step, "x".repeat(600_000))), request.processId()));
        }
        createProcess("oversized-child", "case-a02-child");
        Awaitility.await().atMost(PATIENCE).untilAsserted(() ->
                assertThat(processStatus("case-a02-child")).as("steps %s", stepStatuses("case-a02-child")).contains("ERROR"));
        assertThat(stepStatuses("case-a02-child")).containsEntry("child", "ERROR");
    }
}
