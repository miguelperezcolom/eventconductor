package io.mateu.workflow.worker.api;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A trial run goes through the dispatcher a real task goes through — and its answer comes back instead of going out. */
class RegistryTaskTrialRunnerTest {

    record Quote(String roomType, int nights) {}

    record Price(int total) {}

    static TaskExecutionRequested task(String taskId, List<Variable> variables) {
        return new TaskExecutionRequested("try-1", null, "wd", "price", taskId, variables, 1);
    }

    final RegistryTaskTrialRunner runner = new RegistryTaskTrialRunner(new TaskRegistry(List.of(
            new TaskRegistration<>("price-stay", 1, "pricing", Quote.class, Price.class, (input, context) -> {
                context.observe("response", Map.of("rate", 120));
                if (input.nights() <= 0) {
                    throw new TaskFailure("NO_NIGHTS", "a stay needs at least one night", false);
                }
                return new Price(input.nights() * 120);
            }))));

    @Test
    void servesWhatTheRegistryServes() {
        assertThat(runner.serves("price-stay@1")).isTrue();
        assertThat(runner.serves("price-stay")).isTrue();
        assertThat(runner.serves("price-stay@2")).isFalse();
        assertThat(runner.serves("http-call@1")).isFalse();
        assertThat(runner.serves(null)).isFalse();
    }

    @Test
    void answersTheBoundOutputsAndWhatTheHandlerObserved() {
        var outcome = runner.run(task("price-stay@1", List.of(new Variable("roomType", "suite"), new Variable("nights", "3"))));

        assertThat(outcome.completed()).isTrue();
        assertThat(outcome.variables()).containsExactly(new Variable("total", "360"));
        assertThat(outcome.observed()).containsEntry("response", Map.of("rate", 120));
    }

    @Test
    void aBusinessFailureIsAFailedOutcome() {
        var outcome = runner.run(task("price-stay@1", List.of(new Variable("nights", "0"))));

        assertThat(outcome.completed()).isFalse();
        assertThat(outcome.reason()).contains("NO_NIGHTS").contains("at least one night");
        assertThat(outcome.observed()).containsKey("response");
    }

    @Test
    void aTaskNobodyServesIsAFailedOutcome() {
        var outcome = runner.run(task("unknown@1", List.of()));
        assertThat(outcome.completed()).isFalse();
        assertThat(outcome.reason()).contains("No task handler");
    }
}
