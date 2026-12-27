package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A process rolled back while one of its branches queues for a lock leaves the queue, and no step of it says it still waits. */
class RollbackWhileQueuedForALockJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private void deploySaga() {
        Definitions.deploy(definitions, """
                id: saga-in-a-queue
                name: saga
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: book, type: ACTION, name: b, topic: w, compensable: true, compensationStepId: unbook, preconditionStepId: start}
                  - {id: fork, type: FORK, name: f, preconditionStepId: book}
                  - {id: lock, type: LOCK, name: l, lockName: booking, lockKey: bookingId, preconditionStepId: fork}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: join, type: JOIN, name: j, preconditionStepIds: [lock, pay]}
                  - {id: end, type: END, name: e, preconditionStepId: join}
                  - {id: unbook, type: ACTION, name: u, topic: w}
                """);
    }

    private void run(boolean theSagaQueues) {
        deploySaga();
        var release = new AtomicReference<TestWorker.WorkerCallback>();
        worker.on("work", (request, callback, n) -> release.compareAndSet(null, callback));
        createProcess("lock-serialization", "holder", new Variable("bookingId", "B"));
        await().atMost(TIMEOUT).until(() -> release.get() != null);
        var pay = new AtomicReference<TestWorker.WorkerCallback>();
        worker.on("pay", (request, callback, n) -> pay.set(callback));
        createProcess("saga-in-a-queue", "saga", new Variable("bookingId", theSagaQueues ? "B" : "other"));
        await().atMost(TIMEOUT).until(() -> step("saga", "pay").getStatus() == StepExecutionStatus.PENDING && pay.get() != null
                && step("saga", "lock").getStatus() == (theSagaQueues ? StepExecutionStatus.WAITING_ON_LOCK : StepExecutionStatus.COMPLETED));
        pay.get().fail();
        awaitStatus("saga", ProcessStatus.COMPENSATED);
        worker.on("work", TestWorker.succeed());
        createProcess("lock-serialization", "next", new Variable("bookingId", "B"));
        release.get().complete();
        awaitStatus("next", ProcessStatus.COMPLETED);
        assertThat(jdbc.queryForObject("select count(*) from process_lock_waiter", Integer.class)).isZero();
        assertThat(step("saga", "lock").getStatus()).as("the LOCK step of a process that is COMPENSATED").isEqualTo(theSagaQueues ? StepExecutionStatus.CANCELLED : StepExecutionStatus.COMPLETED);
    }

    @Test
    void rolledBackWithTheLockFree() {
        run(false);
    }

    @Test
    void rolledBackWhileItQueues() {
        run(true);
    }
}
