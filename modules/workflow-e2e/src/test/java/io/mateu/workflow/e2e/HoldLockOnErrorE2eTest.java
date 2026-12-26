package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * {@code processLock.holdOnError}: a process that fails keeps its locks while it waits for an operator, so the
 * next process for the key does not run on what it left half done. Retried, it runs on under them; cancelled,
 * it lets them go. The lease does not take them away meanwhile.
 */
class HoldLockOnErrorE2eTest extends AbstractE2eTest {

    @Autowired io.mateu.workflow.application.usecases.lock.ExpireLockLeasesUseCase expireLeases;

    /** A reaper pass two days from now: every ordinary lease has run out. */
    private void reapTwoDaysLater() {
        reapLater(2);
    }

    private void reapLater(int days) {
        EngineClock.set(java.time.Clock.offset(EngineClock.system(), Duration.ofDays(days)));
        try {
            expireLeases.handle();
        } finally {
            EngineClock.reset();
        }
    }

    private static Variable account(String id) {
        return new Variable("accountId", id);
    }

    private void failFirstRun(String first, String second, String accountId) {
        worker.on("post", TestWorker.deferForever());
        createProcess("process-lock-hold-on-error", first, account(accountId));
        createProcess("process-lock-hold-on-error", second, account(accountId));
        assertThat(step(second, "post").getStatus()).isEqualTo(StepExecutionStatus.CREATED);

        updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(
                step(first, "post").id(), List.of(), "the ledger refused the charge", StepExecutionStatus.ERROR));
        assertThat(process(first).getStatus()).isEqualTo(ProcessStatus.ERROR);
    }

    @Test
    void theNextRunWaitsUntilTheFailedOneIsRetriedToAnEnd() {
        failFirstRun("hoe-A", "hoe-B", "ACC-1");

        // The failed run keeps the account: the next one does not start, not even after the lease would have run out.
        reapTwoDaysLater();
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(step("hoe-B", "post").getStatus()).isEqualTo(StepExecutionStatus.CREATED));

        // The operator retries it; it runs again under the lock, ends, and only then is the next one admitted.
        retryProcessUseCase.handle(new RetryProcessCommand(process("hoe-A").getId()));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(step("hoe-A", "post").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
        assertThat(step("hoe-B", "post").getStatus()).isEqualTo(StepExecutionStatus.CREATED);

        updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(
                step("hoe-A", "post").id(), List.of(), "", StepExecutionStatus.COMPLETED));
        assertThat(process("hoe-A").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(step("hoe-B", "post").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
    }

    @Test
    void cancellingTheFailedRunLetsTheNextOneIn() {
        failFirstRun("hoe-C", "hoe-D", "ACC-2");

        cancelProcessUseCase.handle(new CancelProcessCommand(process("hoe-C").getId()));

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(step("hoe-D", "post").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
    }

    @Test
    void aRetriedRunGetsItsLeaseBack() {
        failFirstRun("hoe-E", "hoe-F", "ACC-3");
        retryProcessUseCase.handle(new RetryProcessCommand(process("hoe-E").getId()));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(step("hoe-E", "post").getStatus()).isEqualTo(StepExecutionStatus.PENDING));

        // Running again, it is a holder like any other: it keeps the lock while it runs, and the reaper passes it on
        // if the run ends without letting it go.
        reapTwoDaysLater();
        assertThat(step("hoe-F", "post").getStatus()).isEqualTo(StepExecutionStatus.CREATED);
        processRepository.save(process("hoe-E").withStatus(ProcessStatus.CANCELLED));
        reapLater(3);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(step("hoe-F", "post").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
    }
}
