package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** "That step then runs once per step it undoes": a failed run and its fallback settle one step's work, not the other's. */
class SharedCompensationFallbackE2eTest extends AbstractE2eTest {

    @Test void controlWithoutAFailureEachStepIsUndone() {
        worker.on("pay", TestWorker.fail());
        createProcess("shared-fallback", "case-02-ok");
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(process("case-02-ok").getStatus()).isEqualTo(ProcessStatus.COMPENSATED));
        assertThat(worker.invocationsOf("cancel-room")).isEqualTo(2);
    }

    @Test void theFallbackOfOneStepDoesNotSettleTheOther() {
        worker.on("pay", TestWorker.fail());
        worker.on("cancel-room", TestWorker.failThenSucceed(1));
        createProcess("shared-fallback", "case-02-ko");
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(process("case-02-ko").getStatus()).isIn(ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED));
        // room2's cancellation failed and was done by hand; room1's still has to be done, one way or the other.
        if (process("case-02-ko").getStatus() == ProcessStatus.COMPENSATED) {
            assertThat(worker.invocationsOf("cancel-room") - 1 + worker.invocationsOf("by-hand"))
                    .as("rooms undone, of the 2 booked, in a process that says COMPENSATED").isEqualTo(2);
        }
    }

    /** The same inside a group: both rooms are undone before the group's route starts, and it does start. */
    @Test void aGroupUndoesBothAndThenTakesItsRoute() {
        worker.on("pay", TestWorker.fail());
        worker.on("cancel-room", TestWorker.failThenSucceed(1));
        createProcess("group-shared-fallback", "case-02-group");
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(process("case-02-group").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("cancel-room")).isEqualTo(2);
        assertThat(worker.invocationsOf("by-hand")).isEqualTo(1);
        assertThat(worker.invocationsOf("alternatives")).isEqualTo(1);
    }
}
