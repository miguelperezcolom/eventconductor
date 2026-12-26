package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

/** {@link EngineResolvedCompensationE2eTest} and {@link LockQueueWithinAProcessE2eTest} over the JPA store and the outbox relay. */
class CompensationAndLockVariantsJpaE2eTest extends AbstractJpaE2eTest {

    @Test void aPublishEventCompensation() { compensates("comp-publish"); }
    @Test void aTransformCompensation() { compensates("comp-transform"); }
    @Test void controlAnActionCompensation() { compensates("comp-action"); }

    private void compensates(String definition) {
        worker.on("pay", TestWorker.fail());
        createProcess(definition, "case-09-" + definition);
        awaitStatus("case-09-" + definition, ProcessStatus.COMPENSATED);
    }

    @Test void twoBranchesQueuedForTheSameHotel() { twoBranches("J1", "J1"); }
    @Test void controlDifferentHotels() { twoBranches("J2", "J3"); }

    private void twoBranches(String a, String b) {
        var release = new AtomicReference<TestWorker.WorkerCallback>();
        worker.on("hold", (req, cb, n) -> release.compareAndSet(null, cb));
        createProcess("holder", "case-09-h", new Variable("hotel", a));
        org.awaitility.Awaitility.await().atMost(TIMEOUT).until(() -> release.get() != null);
        createProcess("two-locks", "case-09-t", new Variable("hotelA", a), new Variable("hotelB", b));
        org.awaitility.Awaitility.await().atMost(TIMEOUT).until(() -> processOpt("case-09-t").isPresent()
                && step("case-09-t", "lock-a").getStatus() == io.mateu.workflow.domain.aggregates.StepExecutionStatus.WAITING_ON_LOCK);
        release.get().complete();
        awaitStatus("case-09-t", ProcessStatus.COMPLETED);
    }
}
