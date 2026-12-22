package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.process.pause.PauseProcessCommand;
import io.mateu.workflow.application.usecases.process.pause.PauseProcessUseCase;
import io.mateu.workflow.application.usecases.process.resume.ResumeProcessCommand;
import io.mateu.workflow.application.usecases.process.resume.ResumeProcessUseCase;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A step that fails for good while its process is paused. The pause holds the flow — "no new steps start", and
 * failure handling "engages once the process is resumed" (reference/statuses) — so nothing is undone during it,
 * and on resume the failure is handled as it would have been: the saga rolls back, a step group recovers and
 * goes on at its route.
 */
class FailureWhilePausedE2eTest extends AbstractE2eTest {

    @Autowired PauseProcessUseCase pauseProcessUseCase;
    @Autowired ResumeProcessUseCase resumeProcessUseCase;

    private void fail(TaskExecutionRequested task) {
        updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(task.taskExecutionId(), List.of(), "boom",
                StepExecutionStatus.ERROR, false, task.attempt(), task.invocationId(), false, null));
    }

    @Test
    void aSagaDoesNotRollBackWhileItsProcessIsPausedAndDoesOnceResumed() {
        var ship = new AtomicReference<TaskExecutionRequested>();
        worker.on("charge", TestWorker.succeed());
        worker.on("ship", (request, callback, n) -> ship.set(request));
        worker.on("refund", TestWorker.succeed());
        createProcess("compensation", "paused-saga");
        var id = process("paused-saga").getId();

        pauseProcessUseCase.handle(new PauseProcessCommand(id));
        fail(ship.get());

        assertThat(worker.invocationsOf("refund")).as("nothing is undone during the pause").isZero();
        assertThat(process("paused-saga").getStatus()).isEqualTo(ProcessStatus.PAUSED);

        resumeProcessUseCase.handle(new ResumeProcessCommand(id));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("paused-saga").getStatus()).isEqualTo(ProcessStatus.COMPENSATED));
        assertThat(worker.invocationsOf("refund")).isEqualTo(1);
    }

    @Test
    void aGroupThatFailedDuringAPauseRecoversAndRoutesOnOnceResumed() {
        var charge = new AtomicReference<TaskExecutionRequested>();
        worker.on("hold-room", TestWorker.succeed());
        worker.on("charge-deposit", (request, callback, n) -> charge.set(request));
        worker.on("release-room", TestWorker.succeed());
        worker.on("offer-alternatives", TestWorker.succeed());
        createProcess("step-group", "paused-group");
        var id = process("paused-group").getId();

        pauseProcessUseCase.handle(new PauseProcessCommand(id));
        fail(charge.get());

        assertThat(worker.invocationsOf("release-room")).as("nothing is undone during the pause").isZero();
        assertThat(worker.invocationsOf("offer-alternatives")).isZero();
        assertThat(process("paused-group").getStatus()).isEqualTo(ProcessStatus.PAUSED);

        resumeProcessUseCase.handle(new ResumeProcessCommand(id));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("paused-group").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("release-room")).isEqualTo(1);
        assertThat(step("paused-group", "offer-alternatives").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
    }
}
