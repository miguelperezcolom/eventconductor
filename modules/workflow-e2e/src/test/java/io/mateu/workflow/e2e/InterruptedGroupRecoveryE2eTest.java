package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.usecases.process.rollback.RollBackProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A group is undoing its work (step-group.yaml: the room and the deposit) when something else happens to its process. */
class InterruptedGroupRecoveryE2eTest extends AbstractE2eTest {

    @Autowired RollBackProcessUseCase rollBack;

    private String state(String key) {
        return "process " + process(key).getStatus() + ": " + steps(key).stream()
                .map(s -> s.getStepId() + (s.isIteration() ? "[i]" : "") + "=" + s.getStatus()).toList();
    }

    /** Cancelled while the room is being released, and picked up again: the room must be released before the flow goes on. */
    @Test void cancelledWhileUndoingAndRetried() {
        var key = "case-12-cancel";
        var completed = new AtomicBoolean();
        worker.on("confirm", TestWorker.fail());
        worker.on("release-room", (req, cb, n) -> { if (n > 1) { completed.set(true); cb.complete(); } });
        createProcess("step-group", key);
        await().atMost(Duration.ofSeconds(10)).until(() -> worker.invocationsOf("release-room") == 1);
        cancelProcessUseCase.handle(new CancelProcessCommand(process(key).getId()));
        assertThat(process(key).getStatus()).isEqualTo(ProcessStatus.CANCELLED);
        retryProcessUseCase.handle(new RetryProcessCommand(process(key).getId()));
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(12)).untilAsserted(() ->
                assertThat(completed.get() || process(key).getStatus() == ProcessStatus.CANCELLED).as(state(key)).isTrue());
    }

    private void rolledBackByItsParent(String key, TestWorker.Behavior byHand, AtomicReference<TestWorker.WorkerCallback> held) {
        worker.on("confirm", TestWorker.fail());
        worker.on("release-room", TestWorker.fail());
        worker.on("release-by-hand", byHand);
        createProcess("step-group", key);
        await().atMost(Duration.ofSeconds(10)).until(() -> held.get() != null);
        rollBack.handle(process(key).getId(), "its parent rolled back");
    }

    /** What a parent's rollback does to a child: a fallback that is releasing the room is part of the undoing. */
    @Test void rolledBackWhileTheFallbackIsReleasingTheRoom() {
        var key = "case-12-child";
        var held = new AtomicReference<TestWorker.WorkerCallback>();
        rolledBackByItsParent(key, (req, cb, n) -> { if (!held.compareAndSet(null, cb)) cb.complete(); }, held);
        assertThat(step(key, "release-by-hand").getStatus().name()).as("the fallback in flight; " + state(key)).isNotEqualTo("CANCELLED");
        held.get().complete();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process(key).getStatus()).as(state(key)).isEqualTo(ProcessStatus.COMPENSATED));
    }
}
