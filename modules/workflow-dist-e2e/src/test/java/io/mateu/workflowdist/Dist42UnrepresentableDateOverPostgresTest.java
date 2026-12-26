package io.mateu.workflowdist;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.WorkerStub;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A worker answers LocalDate.MAX ("no end date") and a TIMER waits for it: PostgreSQL cannot store the due moment. */
class Dist42UnrepresentableDateOverPostgresTest extends AbstractDistTest {

    static ConfigurableApplicationContext pod;

    @BeforeAll
    static void startPod() throws Exception {
        DistInfra.ensureWorkerStarted();
        pod = DistInfra.startOrchestrator(Map.of());
        var definition = new YAMLMapper().readValue("""
                id: far-date
                name: far-date
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: ask, type: ACTION, name: Ask, topic: work, preconditionStepId: start }
                  - { id: x, type: TIMER, name: X, untilVariable: endsOn, preconditionStepId: ask }
                  - { id: end, type: END, name: End, preconditionStepId: x }
                """, WorkflowDefinition.class);
        definition = definition.withSteps(definition.steps().stream().map(s -> s.withWorkflowDefinitionId("far-date")).toList());
        definition.checkInvariants();
        pod.getBean(WorkflowDefinitionRepository.class).save(definition);
    }

    @AfterAll
    static void stopPod() {
        pod.close();
    }

    private String run(String date) {
        WorkerStub.on("far-date", "ask", (request, invocation) -> WorkerStub.sendStatus(request.taskExecutionId(),
                TaskStatus.COMPLETED, List.of(new Variable("endsOn", date)), request.processId()));
        var key = "far-date-" + UUID.randomUUID();
        createProcess("far-date", key);
        return key;
    }

    private void timerIs(String key, String status) {
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(stepStatuses(key)).as("process " + processStatus(key)).containsEntry("x", status));
    }

    @Test
    void controlFarButStorableAndUnreadable() {
        timerIs(run("9999-12-31"), "PENDING");
        timerIs(run("whenever"), "ERROR");
    }

    @Test
    void aDateNoTimestampCanHoldFailsTheTimer() {
        timerIs(run(LocalDate.MAX.toString()), "ERROR");
    }
}
