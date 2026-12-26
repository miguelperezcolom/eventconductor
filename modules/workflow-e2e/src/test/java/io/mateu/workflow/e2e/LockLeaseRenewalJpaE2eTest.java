package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.lock.ExpireLockLeasesUseCase;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase;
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

/** {@link LockLeaseRenewalE2eTest} on a relational database. */
class LockLeaseRenewalJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired ExpireLockLeasesUseCase expireLeases;
    @Autowired UpdateStepExecutionUseCase updateStepExecutionUseCase;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired CancelProcessUseCase cancelProcessUseCase;

    /** Passes of the reaper on each of the next days: a lease renewed once only would be gone. */
    private void reapForThreeDays() {
        try {
            for (int day = 1; day <= 3; day++) {
                EngineClock.set(java.time.Clock.offset(EngineClock.system(), Duration.ofDays(day)));
                expireLeases.handle();
            }
        } finally {
            EngineClock.reset();
        }
    }

    private void start(String definition, String businessKey, String bookingId) {
        createProcess(definition, businessKey, new Variable("bookingId", bookingId));
    }

    private void answer(String businessKey, String stepId, StepExecutionStatus status) {
        updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(
                step(businessKey, stepId).id(), List.of(), "", status));
    }

    private void awaitStep(String businessKey, String stepId, StepExecutionStatus status) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(step(businessKey, stepId).getStatus()).isEqualTo(status));
    }

    /** Whoever was let in is woken from the outbox, a moment later. */
    private void staysAt(String businessKey, String stepId, StepExecutionStatus status) {
        await().during(Duration.ofSeconds(1)).atMost(TIMEOUT).until(() ->
                step(businessKey, stepId).getStatus() == status);
    }

    @Test
    void aLockStepOutlivesItsLeaseWhileItsProcessWorks() {
        worker.on("work", TestWorker.deferForever());
        start("lock-serialization", "lease-A", "LRJ-1");
        awaitStep("lease-A", "work", StepExecutionStatus.PENDING);
        start("lock-serialization", "lease-B", "LRJ-1");
        awaitStep("lease-B", "lock", StepExecutionStatus.WAITING_ON_LOCK);

        reapForThreeDays();
        staysAt("lease-B", "lock", StepExecutionStatus.WAITING_ON_LOCK);

        answer("lease-A", "work", StepExecutionStatus.COMPLETED);
        awaitStep("lease-B", "work", StepExecutionStatus.PENDING);
    }

    @Test
    void aProcessLockOutlivesItsLeaseWhileItsProcessWorks() {
        worker.on("pwork", TestWorker.deferForever());
        start("process-lock-serialization", "lease-C", "LRJ-2");
        awaitStep("lease-C", "pwork", StepExecutionStatus.PENDING);
        start("process-lock-serialization", "lease-D", "LRJ-2");
        await().atMost(TIMEOUT).until(() ->
                jdbc.queryForObject("SELECT count(*) FROM process_lock_waiter", Integer.class) == 1);

        reapForThreeDays();
        staysAt("lease-D", "pwork", StepExecutionStatus.CREATED);

        cancelProcessUseCase.handle(new CancelProcessCommand(process("lease-C").getId()));
        awaitStep("lease-D", "pwork", StepExecutionStatus.PENDING);
    }

    /** What it protects is still being undone. */
    @Test
    void aProcessBeingRolledBackKeepsItsLock() {
        worker.on("refund", TestWorker.deferForever());
        worker.on("charge", TestWorker.succeed());
        worker.on("ship", TestWorker.deferForever());
        start("lock-compensation", "lease-E", "LRJ-3");
        awaitStep("lease-E", "ship", StepExecutionStatus.PENDING);
        start("lock-compensation", "lease-F", "LRJ-3");
        awaitStep("lease-F", "lock", StepExecutionStatus.WAITING_ON_LOCK);
        answer("lease-E", "ship", StepExecutionStatus.ERROR);
        awaitStep("lease-E", "refund", StepExecutionStatus.PENDING);

        reapForThreeDays();
        staysAt("lease-F", "lock", StepExecutionStatus.WAITING_ON_LOCK);

        answer("lease-E", "refund", StepExecutionStatus.COMPLETED);
        awaitStep("lease-F", "ship", StepExecutionStatus.PENDING);
    }

    /** What the lease is for: the process is over and its lock was never let go. */
    @Test
    void theLockOfAProcessThatIsOverIsPassedOn() {
        worker.on("work", TestWorker.deferForever());
        start("lock-serialization", "lease-G", "LRJ-4");
        awaitStep("lease-G", "work", StepExecutionStatus.PENDING);
        start("lock-serialization", "lease-H", "LRJ-4");
        awaitStep("lease-H", "lock", StepExecutionStatus.WAITING_ON_LOCK);
        processRepository.save(process("lease-G").withStatus(ProcessStatus.CANCELLED));

        reapForThreeDays();
        awaitStep("lease-H", "work", StepExecutionStatus.PENDING);
    }
}
