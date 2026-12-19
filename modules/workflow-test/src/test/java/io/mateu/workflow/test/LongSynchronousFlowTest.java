package io.mateu.workflow.test;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A handler that answers at once moves its process on before it returns, so a flow whose steps all do
 * runs on one thread from start to END. Each step used to run on top of the one before, and a hundred or
 * so steps in the thread ran out of stack: the process stayed RUNNING at a step nothing would answer.
 */
@EventConductorTest
class LongSynchronousFlowTest {

    private static final int STEPS = 300;

    @Test
    void aFlowOfHundredsOfStepsThatAnswerAtOnceRunsToItsEnd(WorkflowTestRuntime runtime) throws IOException {
        var yaml = new StringBuilder("""
                id: long-chain
                name: Hundreds of steps, one after another
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                """);
        for (int i = 0; i < STEPS; i++) {
            yaml.append("  - { id: s").append(i).append(", type: ACTION, name: S").append(i)
                    .append(", topic: work, preconditionStepId: ").append(i == 0 ? "start" : "s" + (i - 1)).append(" }\n");
            runtime.whenStep("s" + i).thenComplete();
        }
        yaml.append("  - { id: end, type: END, name: End, preconditionStepId: s").append(STEPS - 1).append(" }\n");
        var file = Files.createTempDirectory("long-chain").resolve("long-chain.yaml");
        Files.writeString(file, yaml);
        runtime.deploy(file);

        var process = runtime.start("long-chain", "long-chain-1", Map.of());

        assertThat(process).isCompleted();
        assertThat(runtime.invocationsOf("s" + (STEPS - 1))).hasSize(1);
    }
}
