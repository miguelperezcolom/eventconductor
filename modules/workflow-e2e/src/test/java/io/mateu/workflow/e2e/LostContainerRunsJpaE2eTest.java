package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.LostIterationWrites;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * {@link LostContainerRunsE2eTest} over JPA and the outbox: the database goes away while a container's runs are
 * written, the relay delivers the event again by itself, and every run is there exactly once.
 */
@Import(LostIterationWrites.class)
class LostContainerRunsJpaE2eTest extends AbstractJpaE2eTest {

    private static final Variable TWO_ROOMS = new Variable("rooms", "[\"101\",\"102\"]");

    @AfterEach
    void databaseBack() {
        LostIterationWrites.disarm();
    }

    private List<StepExecution> runsOf(String businessKey, String stepId) {
        return steps(businessKey).stream().filter(s -> stepId.equals(s.getStepId()) && s.isIteration()).toList();
    }

    @Test
    void aGroupCompensationWhoseRunWasLostRunsOnce() {
        worker.on("hold-room", TestWorker.succeed());
        worker.on("charge-deposit", TestWorker.succeed());
        worker.on("confirm", TestWorker.fail());
        worker.on("refund-deposit", TestWorker.succeed());
        worker.on("release-room", TestWorker.succeed());
        worker.on("offer-alternatives", TestWorker.succeed());
        LostIterationWrites.arm("release-room", 1);

        createProcess("step-group", "jpa-lost-group");

        awaitStatus("jpa-lost-group", ProcessStatus.COMPLETED);
        assertThat(LostIterationWrites.failures()).isEqualTo(1);
        assertThat(worker.invocationsOf("refund-deposit")).isEqualTo(1);
        assertThat(worker.invocationsOf("release-room")).isEqualTo(1);
        assertThat(worker.invocationsOf("offer-alternatives")).isEqualTo(1);
        assertThat(runsOf("jpa-lost-group", "release-room")).hasSize(1);
    }

    @Test
    void aSagaRollbackWhoseRunsWereLostRunsEachOnce() {
        worker.on("book-room", TestWorker.succeed());
        worker.on("pay", TestWorker.fail());
        worker.on("cancel-room", TestWorker.succeed());
        LostIterationWrites.arm("cancel-room", 2);

        createProcess("lost-runs-saga", "jpa-lost-saga", TWO_ROOMS);

        awaitStatus("jpa-lost-saga", ProcessStatus.COMPENSATED);
        assertThat(LostIterationWrites.failures()).isEqualTo(1);
        assertThat(worker.invocationsOf("cancel-room")).isEqualTo(2);
        assertThat(runsOf("jpa-lost-saga", "cancel-room")).extracting(StepExecution::getItemIndex)
                .containsExactlyInAnyOrder(0, 1);
    }

    @Test
    void anAbandonedBranchCleanupWhoseRunWasLostRunsOnce() {
        var answers = new ConcurrentHashMap<String, TestWorker.WorkerCallback>();
        worker.on("book-a", (req, cb, n) -> answers.put("A", cb));
        worker.on("book-b", (req, cb, n) -> answers.put("B", cb));
        worker.on("confirm", (req, cb, n) -> answers.put("confirm", cb));
        worker.on("cancel-b", TestWorker.succeed());
        LostIterationWrites.arm("cancel-b", 1);

        createProcess("fork-xor-race", "jpa-lost-cleanup");
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(answers).containsKeys("A", "B"));
        answers.get("A").complete(List.of(TestWorker.var("bookingId", "A-1")));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(answers).containsKey("confirm"));
        answers.get("B").complete(List.of(TestWorker.var("bookingId", "B-1")));

        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(worker.invocationsOf("cancel-b")).isEqualTo(1));
        assertThat(LostIterationWrites.failures()).isEqualTo(1);
        answers.get("confirm").complete();
        awaitStatus("jpa-lost-cleanup", ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("cancel-b")).isEqualTo(1);
        assertThat(worker.invocationsOf("cancel-a")).isZero();
        assertThat(runsOf("jpa-lost-cleanup", "cancel-b")).hasSize(1);
    }

    @Test
    void aForEachWhoseIterationWasLostRunsEachOnce() {
        worker.on("visit", TestWorker.succeed());
        LostIterationWrites.arm("visit", 2);

        createProcess("lost-runs-foreach", "jpa-lost-foreach", TWO_ROOMS);

        awaitStatus("jpa-lost-foreach", ProcessStatus.COMPLETED);
        assertThat(LostIterationWrites.failures()).isEqualTo(1);
        assertThat(worker.invocationsOf("visit")).isEqualTo(2);
        assertThat(runsOf("jpa-lost-foreach", "visit")).extracting(StepExecution::getItemIndex)
                .containsExactlyInAnyOrder(0, 1);
    }
}
