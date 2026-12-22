package io.mateu.workflow.test;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A definition deployed in a test is held to what an engine on JPA holds it to, and stored the same way: the
 * kit runs on the memory store, which used to keep whatever it was given — so a green test said nothing about
 * whether the definition would import in production, and a deployed definition's tasks named no workflow.
 */
@EventConductorTest
class DeployValidationTest {

    private static final String START = "  - { id: start, type: START, name: Start }\n";

    private static Path write(Path dir, String id, String steps) throws IOException {
        var file = dir.resolve(id + ".ec.yaml");
        Files.writeString(file, "id: " + id + "\nname: " + id + "\nsteps:\n" + steps);
        return file;
    }

    @Test
    void aDefinitionTheEngineWouldRefuseDoesNotDeploy(WorkflowTestRuntime runtime, @TempDir Path dir) throws Exception {
        var invalid = Map.of(
                "twice", START + "  - { id: a, type: ACTION, name: A, topic: a, preconditionStepId: start }\n"
                        + "  - { id: a, type: ACTION, name: A again, topic: a, preconditionStepId: start }\n",
                "no-way-in", "  - { id: a, type: ACTION, name: A, topic: a }\n",
                "two-starts", START + "  - { id: start2, type: START, name: Start 2 }\n",
                "cycle", START + "  - { id: a, type: ACTION, name: A, topic: a, preconditionStepIds: [start, b] }\n"
                        + "  - { id: b, type: ACTION, name: B, topic: a, preconditionStepId: a }\n",
                "each-and-again", START + "  - { id: a, type: ACTION, name: A, topic: a, preconditionStepId: start,\n"
                        + "      forEach: { items: xs, output: out }, repeat: { until: \"iteration >= 3\", maxIterations: 5 } }\n",
                "typo", START + "  - { id: charge, type: ACTION, name: Charge, topic: a, timeout: 60,\n"
                        + "      onTimeoutStepId: cancel-bookng, preconditionStepId: start }\n"
                        + "  - { id: cancel-booking, type: ACTION, name: Cancel, topic: a,\n"
                        + "      preconditions: [ { stepId: charge, expression: \"false\" } ] }\n");
        for (var entry : invalid.entrySet()) {
            var file = write(Files.createDirectories(dir.resolve(entry.getKey())), entry.getKey(), entry.getValue());

            assertThatThrownBy(() -> runtime.deploy(file)).as(entry.getKey())
                    .isInstanceOf(AssertionError.class).hasMessageContaining("did not import");
            assertThatThrownBy(() -> runtime.start(entry.getKey())).as(entry.getKey() + " is not there to start")
                    .isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void aDeployedDefinitionsTasksNameTheirWorkflowAndAreStubbedByTopic(WorkflowTestRuntime runtime, @TempDir Path dir)
            throws Exception {
        runtime.deploy(write(dir, "deployed-plain", START
                + "  - { id: work, type: ACTION, name: Work, topic: plain-work, preconditionStepId: start }\n"
                + "  - { id: done, type: END, name: Done, preconditionStepId: work }\n"));
        runtime.whenTask("plain-work").thenComplete();

        var run = runtime.start("deployed-plain", "plain-1", Map.of());

        assertThat(run).isCompleted();
        assertThat(runtime.invocationsOf("work")).singleElement().satisfies(invocation -> {
            assertThat(invocation.workflowDefinitionId()).isEqualTo("deployed-plain");
            assertThat(invocation.topic()).isEqualTo("plain-work");
        });
    }

    /** A timeout routed to its on-timeout step runs that step; with the id misspelled it used to run nothing. */
    @Test
    void aTimeoutIsRoutedToItsOnTimeoutStep(WorkflowTestRuntime runtime, @TempDir Path dir) throws Exception {
        runtime.deploy(write(dir, "deployed-deadline", START
                + "  - { id: charge, type: ACTION, name: Charge, topic: slow-charge, timeout: 60,\n"
                + "      onTimeoutStepId: cancel-booking, preconditionStepId: start }\n"
                + "  - { id: ship, type: ACTION, name: Ship, topic: ship, preconditionStepId: charge }\n"
                + "  - { id: cancel-booking, type: ACTION, name: Cancel, topic: cancel,\n"
                + "      preconditions: [ { stepId: charge, expression: \"false\" } ] }\n"));
        runtime.whenTask("slow-charge").thenTimeout();
        runtime.whenTask("cancel").thenComplete();
        runtime.whenTask("ship").thenComplete();

        var run = runtime.start("deployed-deadline", "deadline-1", Map.of());
        runtime.advanceTime(Duration.ofMinutes(5));

        assertThat(run).isCompleted().hasStepStatus("cancel-booking", StepExecutionStatus.COMPLETED);
        assertThat(runtime.invocationsOf("ship")).isEmpty();
    }

    /**
     * A link that discards, on a step whose own guard discards too, discards: each alone always did, and the two
     * together were read as a wait — the process stayed RUNNING with the step CREATED and nothing to wake it.
     */
    @Test
    void aDiscardingLinkOnAStepWithItsOwnGuardIsABranchNotTaken(WorkflowTestRuntime runtime, @TempDir Path dir)
            throws Exception {
        runtime.whenTask("guard-a").thenComplete();
        runtime.whenTask("guard-b").thenComplete();
        for (var variant : List.of("link", "step", "both")) {
            var link = variant.equals("step") ? "{ stepId: a }"
                    : "{ stepId: a, expression: \"q == 'yes'\", onFalse: DISCARD }";
            var stepGuard = variant.equals("link") ? "" : ", preconditionExpression: \"p == 'yes'\"";
            var id = "deployed-guard-" + variant;
            runtime.deploy(write(Files.createDirectories(dir.resolve(variant)), id, START
                    + "  - { id: a, type: ACTION, name: A, topic: guard-a, preconditionStepId: start }\n"
                    + "  - { id: b, type: ACTION, name: B, topic: guard-b, preconditions: [ " + link + " ]" + stepGuard + " }\n"
                    + "  - { id: done, type: END, name: Done, preconditionStepId: b }\n"));

            var skipped = runtime.start(id, id + "-no", Map.of("p", "no", "q", "no"));
            assertThat(skipped).as(variant).hasStatus(ProcessStatus.COMPLETED).hasStepStatus("b", StepExecutionStatus.CANCELLED);

            var taken = runtime.start(id, id + "-yes", Map.of("p", "yes", "q", "yes"));
            assertThat(taken).as(variant).isCompleted().hasStepStatus("b", StepExecutionStatus.COMPLETED);
        }
    }
}
