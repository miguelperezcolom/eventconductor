package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** LOCK: "if another process holds it, this one parks the step and is admitted when the lock frees". */
class LockQueueWithinAProcessE2eTest extends AbstractE2eTest {

    private AtomicReference<TestWorker.WorkerCallback> holder(String key, String hotel) {
        var release = new AtomicReference<TestWorker.WorkerCallback>();
        worker.on("hold", (req, cb, n) -> release.compareAndSet(null, cb));
        createProcess("holder", key, new Variable("hotel", hotel));
        assertThat(release.get()).isNotNull();
        return release;
    }

    private void twoBranches(String key, String a, String b) {
        var release = holder(key + "-holder", a);
        createProcess("two-locks", key, new Variable("hotelA", a), new Variable("hotelB", b));
        release.get().complete();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(process(key).getStatus())
                .as("lock-a %s, lock-b %s", step(key, "lock-a").getStatus(), step(key, "lock-b").getStatus())
                .isEqualTo(ProcessStatus.COMPLETED));
    }

    @Test void controlTwoBranchesOnDifferentHotels() { twoBranches("case-03-ctl", "H1", "H2"); }

    @Test void twoBranchesQueuedForTheSameHotelAreBothAdmitted() { twoBranches("case-03-two", "H3", "H3"); }

    @Test void aStepCancelledWhileQueuedDoesNotTakeTheLockLater() {
        var release = holder("case-03-g-holder", "H4");
        worker.on("check", TestWorker.fail());
        worker.on("ask-person", TestWorker.deferForever());   // days, for a person
        createProcess("group-lock", "case-03-g", new Variable("hotel", "H4"));
        assertThat(step("case-03-g", "lock").getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
        assertThat(process("case-03-g").getStatus()).isEqualTo(ProcessStatus.RUNNING);
        release.get().complete();

        worker.on("hold", TestWorker.succeed());
        createProcess("holder", "case-03-next", new Variable("hotel", "H4"));
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(process("case-03-next").getStatus())
                .as("the next process on the hotel; its LOCK is " + step("case-03-next", "lock").getStatus())
                .isEqualTo(ProcessStatus.COMPLETED));
    }
}
