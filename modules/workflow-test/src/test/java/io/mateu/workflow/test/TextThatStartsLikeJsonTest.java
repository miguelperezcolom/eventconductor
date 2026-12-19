package io.mateu.workflow.test;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A variable is read as structure when it <em>is</em> a JSON object or array — all of it. Text that merely
 * starts with one used to be cut at the end of that first value wherever a step had an input mapping or a
 * forEach gathered its output: {@code [4711] Login fails on Safari} reached the worker as {@code [4711]}.
 */
@EventConductorTest
class TextThatStartsLikeJsonTest {

    @Test
    void textThatStartsWithAJsonValueReachesAStepAndAForEachOutputWhole(WorkflowTestRuntime runtime) {
        runtime.whenTask("show-ticket").thenComplete();
        runtime.whenTask("note-item").thenAnswer(task ->
                TaskOutcome.complete(Map.of("note", "[" + task.variable("item") + "] see the ticket")));

        var run = runtime.start("ticket-notes", "T-1", Map.of(
                "title", "[4711] Login fails on Safari",
                "todo", "[ ] buy milk",
                "payload", "{\"a\":1} <- sample",
                "lines", List.of("1", "2")));

        assertThat(run).isCompleted();
        assertThat(runtime.invocationsOf("show").getFirst().variables())
                .containsEntry("title", "[4711] Login fails on Safari")
                .containsEntry("todo", "[ ] buy milk")
                .containsEntry("payload", "{\"a\":1} <- sample")
                // and what is JSON from end to end is still handed on as the structure it is
                .containsEntry("lines", "[\"1\",\"2\"]");
        assertThat(run.variable("notes"))
                .isEqualTo("[{\"note\":\"[1] see the ticket\"},{\"note\":\"[2] see the ticket\"}]");
    }
}
