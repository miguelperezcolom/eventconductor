package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The hotel confirms the booking after the step timed out and the saga rolled back: the room exists. */
class LateCompletionAfterATimeoutE2eTest extends AbstractE2eTest {
    @Test void theLateWorkIsUndone() throws Exception {
        var late = new AtomicReference<TestWorker.WorkerCallback>();
        worker.on("room", (req, cb, n) -> late.set(cb));
        createProcess("late-timeout", "case-11");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(process("case-11").getStatus())
                .isIn(ProcessStatus.ERROR, ProcessStatus.COMPENSATED));
        late.get().complete();
        Thread.sleep(2000);
        assertThat(worker.invocationsOf("cancel-room")).as("process %s, room %s", process("case-11").getStatus(), step("case-11", "room").getStatus()).isEqualTo(1);
    }
}
