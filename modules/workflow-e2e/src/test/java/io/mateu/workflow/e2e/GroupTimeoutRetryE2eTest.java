package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.process.restart.RestartProcessCommand;
import io.mateu.workflow.application.usecases.process.restart.RestartProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** An operator who retries a process whose group ran out of time gets a run, not the old deadline again. */
class GroupTimeoutRetryE2eTest extends AbstractE2eTest {

    @Autowired RestartProcessUseCase restart;

    private void timesOutThen(String key, Runnable operator) {
        // The supplier is down at first, and answers within half a second (well inside PT2S) once it is back.
        worker.on("call", (req, cb, n) -> {
            if (n > 1) Thread.startVirtualThread(() -> { try { Thread.sleep(500); } catch (InterruptedException e) { return; } cb.complete(); });
        });
        createProcess("group-clock", key);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(process(key).getStatus()).isEqualTo(ProcessStatus.ERROR));
        operator.run();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(process(key).getStatus())
                .as("call: %s, dispatched %s times", step(key, "call").getStatus(), worker.invocationsOf("call"))
                .isEqualTo(ProcessStatus.COMPLETED));
    }

    @Test void controlRestart() {
        timesOutThen("case-05-ctl", () -> restart.handle(new RestartProcessCommand(process("case-05-ctl").getId())));
    }

    @Test void retry() {
        timesOutThen("case-05-r", () -> retryProcessUseCase.handle(
                new io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand(process("case-05-r").getId())));
    }
}
