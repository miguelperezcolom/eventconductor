package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Embedded dispatch with its defaults — memory persistence, workers answering on the thread that
 * dispatched them — runs a synchronous flow on one thread from start to END. Every step used to run on
 * top of the one before, so about a hundred steps deep the thread ran out of stack: the worker's
 * StackOverflowError failed nothing that could still be failed, and the process stayed RUNNING for good.
 * A long flow needs no long definition: a sequential forEach and a {@code repeat} get there too.
 */
class LongSynchronousFlowE2eTest extends AbstractE2eTest {

    @Test
    void aSequentialForEachOverHundredsOfItemsRunsEveryOne() {
        worker.on("line", TestWorker.succeed());
        var lines = IntStream.range(0, 400).mapToObj(i -> "\"l" + i + "\"")
                .collect(Collectors.joining(",", "{\"lines\":[", "]}"));

        createProcess("foreach-sequential", "long-foreach", new Variable("order", lines));

        assertThat(process("long-foreach").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("line")).isEqualTo(400);
        assertThat(steps("long-foreach")).allMatch(step -> step.getStatus() == StepExecutionStatus.COMPLETED);
    }

    @Test
    void aRepeatThatNeedsHundredsOfPassesReachesItsCondition() {
        worker.on("poll", (request, callback, n) -> callback.complete(List.of(TestWorker.var("done", n < 300 ? "no" : "yes"))));

        createProcess("repeat-many-passes", "long-repeat");

        assertThat(process("long-repeat").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("poll")).isEqualTo(300);
    }
}
