package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.lock.ExpireLockLeasesUseCase;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessUseCase;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** {@code processLock.holdOnError} on the JDBC lock store: the lease is suspended in the row, and given back. */
class HoldLockOnErrorJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired UpdateStepExecutionUseCase updateStepExecutionUseCase;
    @Autowired RetryProcessUseCase retryProcessUseCase;
    @Autowired CancelProcessUseCase cancelProcessUseCase;
    @Autowired ExpireLockLeasesUseCase expireLeases;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    /**
     * The process shows ERROR as soon as its step's failure is saved; the lock is pinned by the step-over that
     * follows. Reaping in between would test the lease, not the pin: wait until the row has no deadline.
     */
    private void awaitPinned(String businessKey) {
        String processId = process(businessKey).getId();
        await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM process_lock WHERE holder_process_id = ? AND lease_deadline_at IS NULL",
                Integer.class, processId) == 1);
    }

    private void reapTwoDaysLater() {
        EngineClock.set(java.time.Clock.offset(EngineClock.system(), Duration.ofDays(2)));
        try {
            expireLeases.handle();
        } finally {
            EngineClock.reset();
        }
    }

    private void awaitStep(String businessKey, String stepId, StepExecutionStatus status) {
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(step(businessKey, stepId).getStatus()).isEqualTo(status));
    }

    @Test
    void aFailedRunKeepsTheKeyThroughTheReaperUntilItIsRetriedOrCancelled() {
        worker.on("post", TestWorker.deferForever());
        var account = new Variable("accountId", "ACC-J1");
        createProcess("process-lock-hold-on-error", "hoej-A", account);
        awaitStep("hoej-A", "post", StepExecutionStatus.PENDING);
        createProcess("process-lock-hold-on-error", "hoej-B", account);
        await().atMost(TIMEOUT).until(() -> processOpt("hoej-B").isPresent());

        updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(
                step("hoej-A", "post").id(), List.of(), "the ledger refused the charge", StepExecutionStatus.ERROR));
        awaitStatus("hoej-A", ProcessStatus.ERROR);
        awaitPinned("hoej-A");

        reapTwoDaysLater();
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).until(() ->
                steps("hoej-B").stream().noneMatch(s -> "post".equals(s.getStepId())
                        && s.getStatus() == StepExecutionStatus.PENDING));

        // Retried, it runs again under the lock with a lease of its own: the reaper passes the key on if the run ends
        // without letting it go.
        retryProcessUseCase.handle(new RetryProcessCommand(process("hoej-A").getId()));
        awaitStep("hoej-A", "post", StepExecutionStatus.PENDING);
        processRepository.save(process("hoej-A").withStatus(ProcessStatus.CANCELLED));
        reapTwoDaysLater();
        awaitStep("hoej-B", "post", StepExecutionStatus.PENDING);
    }

    @Test
    void cancellingTheFailedRunLetsTheNextOneIn() {
        worker.on("post", TestWorker.deferForever());
        var account = new Variable("accountId", "ACC-J2");
        createProcess("process-lock-hold-on-error", "hoej-C", account);
        awaitStep("hoej-C", "post", StepExecutionStatus.PENDING);
        createProcess("process-lock-hold-on-error", "hoej-D", account);
        await().atMost(TIMEOUT).until(() -> processOpt("hoej-D").isPresent());
        updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(
                step("hoej-C", "post").id(), List.of(), "the ledger refused the charge", StepExecutionStatus.ERROR));
        awaitStatus("hoej-C", ProcessStatus.ERROR);

        cancelProcessUseCase.handle(new CancelProcessCommand(process("hoej-C").getId()));

        awaitStep("hoej-D", "post", StepExecutionStatus.PENDING);
    }
}
