package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Work the flow gave up is undone, whatever ends the run meanwhile; and a forEach times out with its group. */
class EndWhileUndoingE2eTest extends AbstractE2eTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @Test
    void aForEachOutOfTimeWithItsGroupTakesTheGroupsTimeoutRoute() {
        worker.on("ask-supplier", TestWorker.deferForever());
        worker.on("escalate", TestWorker.succeed());
        worker.on("offer-alternatives", TestWorker.succeed());
        createProcess("step-group-foreach-timeout", "group-foreach", new Variable("suppliers", "[\"a\",\"b\"]"));

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(process("group-foreach").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("escalate")).isEqualTo(1);
        assertThat(worker.invocationsOf("offer-alternatives")).isZero();
    }

    /** The END cancelled the compensation in flight, and what the group had held stayed held. */
    @Test
    void anEndOnAnotherBranchDoesNotStopAFailedGroupFromUndoingItsWork() {
        var other = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        var undoing = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        worker.on("hold-room", TestWorker.succeed());
        worker.on("hold-table", TestWorker.succeed());
        worker.on("charge-deposit", TestWorker.failWith("declined"));
        worker.on("other", (request, callback, n) -> other.add(callback));
        worker.on("release-table", (request, callback, n) -> undoing.add(callback));
        worker.on("release-room", TestWorker.succeed());
        createProcess("step-group-end-elsewhere", "group-end");
        await().atMost(TIMEOUT).until(() -> undoing.size() == 1);

        other.getFirst().complete();
        assertThat(process("group-end").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("release-room")).as("one at a time").isZero();
        undoing.getFirst().complete();

        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(steps("group-end").stream()
                .filter(s -> List.of("release-table", "release-room").contains(s.getStepId()) && !s.isIteration() && !s.isSuperseded()))
                .hasSize(2).allMatch(s -> s.getStatus() == StepExecutionStatus.COMPLETED));
        assertThat(worker.invocationsOf("release-table")).isEqualTo(1);
        assertThat(worker.invocationsOf("release-room")).isEqualTo(1);
        assertThat(process("group-end").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
    }

    @Test
    void workThatCompletesAfterTheRunContinuedAsNewIsUndone() {
        var bookings = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        worker.on("book", (request, callback, n) -> bookings.add(callback));
        worker.on("unbook", TestWorker.succeed());
        createProcess("can-fork-late", "can-late", new Variable("run", "1"));
        assertThat(processRepository.findAllByBusinessKey("can-late")).hasSize(2)
                .allMatch(run -> run.getStatus() == ProcessStatus.COMPLETED);

        bookings.getFirst().complete();

        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(worker.invocationsOf("unbook")).isEqualTo(1));
        assertThat(processRepository.findAllByBusinessKey("can-late")).allMatch(run -> run.getStatus() == ProcessStatus.COMPLETED);
    }

    /** The fallback was cancelled half-way like the compensation was: the table stayed held, the room too. */
    @Test
    void anEndOnAnotherBranchDoesNotStopTheFallbackOfAFailedCompensation() {
        var other = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        var byHand = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        worker.on("hold-room", TestWorker.succeed());
        worker.on("hold-table", TestWorker.succeed());
        worker.on("charge-deposit", TestWorker.failWith("declined"));
        worker.on("other", (request, callback, n) -> other.add(callback));
        worker.on("release-table", TestWorker.failWith("the restaurant does not answer"));
        worker.on("release-table-by-hand", (request, callback, n) -> byHand.add(callback));
        worker.on("release-room", TestWorker.succeed());
        createProcess("step-group-end-fallback", "group-end-fallback");
        await().atMost(TIMEOUT).until(() -> byHand.size() == 1);

        other.getFirst().complete();
        assertThat(process("group-end-fallback").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("release-room")).as("one at a time").isZero();
        byHand.getFirst().complete();

        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(worker.invocationsOf("release-room")).isEqualTo(1));
        assertThat(steps("group-end-fallback")).filteredOn(s -> s.getStepId().equals("release-table-by-hand")
                && !s.isSuperseded() && !s.isIteration()).singleElement().satisfies(s -> assertThat(s.getStatus()).isEqualTo(StepExecutionStatus.COMPLETED));
        assertThat(process("group-end-fallback").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
    }
}
