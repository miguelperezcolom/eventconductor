package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A definition needs no END: it completes when nothing is left to run. A last step that repeats still has
 * something to run after each pass that does not meet its condition — the process was marked COMPLETED after
 * the first pass (its parent told, its locks released, no cancel possible) while the loop went on.
 */
class LoopWithoutEndE2eTest extends AbstractE2eTest {

    @Test
    void aProcessThatEndsOnARepeatingStepIsNotCompletedBeforeTheLoopIs() {
        worker.on("poll", (request, callback, pass) -> {
            if (pass == 1) {
                callback.complete(java.util.List.of(TestWorker.var("paymentStatus", "PENDING")));
            }
            // The second pass is left at the worker: the loop is under way.
        });

        createProcess("repeat-no-end", "loop-no-end");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(worker.invocationsOf("poll")).isEqualTo(2));
        assertThat(process("loop-no-end").getStatus()).isEqualTo(ProcessStatus.RUNNING);
        assertThat(process("loop-no-end").getFinished()).isNull();
    }

    @Test
    void itCompletesWhenTheLoopExits() {
        worker.on("poll", (request, callback, pass) -> callback.complete(java.util.List.of(
                TestWorker.var("paymentStatus", pass < 3 ? "PENDING" : "SETTLED"))));

        createProcess("repeat-no-end", "loop-no-end-done");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("loop-no-end-done").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("poll")).isEqualTo(3);
    }
}
