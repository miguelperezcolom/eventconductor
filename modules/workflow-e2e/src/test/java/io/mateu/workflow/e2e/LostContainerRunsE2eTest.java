package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.domain.StepExecutionStatusChanged;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.LostIterationWrites;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventCommand;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventUseCase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A container stored without all of its runs — the database went away between the container and its iterations,
 * where nothing makes those writes one (MongoDB; the memory store here) — gets the missing runs when an event of its
 * process is delivered again, and never a run twice: a step group's compensation, a saga rollback over a forEach, the
 * cleanup of a branch an XOR join abandoned, and a forEach. Found by the chaos nightly (embedded-mongo, seed 99574):
 * the process stayed RUNNING for good. The same over JPA, where the relay redelivers by itself, is
 * {@link LostContainerRunsJpaE2eTest}.
 */
@Import(LostIterationWrites.class)
class LostContainerRunsE2eTest extends AbstractE2eTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final Variable TWO_ROOMS = new Variable("rooms", "[\"101\",\"102\"]");

    @Autowired ProcessDomainEventUseCase processDomainEventUseCase;

    @AfterEach
    void databaseBack() {
        LostIterationWrites.disarm();
    }

    /** Runs {@code drive}; the failure the lost write raises on the way is the database's, and expected. */
    private static void tolerating(Runnable drive) {
        try {
            drive.run();
        } catch (RuntimeException expected) {
            // the database went away
        }
    }

    /** Delivers again an event of the process (its START completing), as the outbox does after a failed delivery. */
    private void redeliver(String businessKey) {
        var start = step(businessKey, "start");
        processDomainEventUseCase.handle(new ProcessDomainEventCommand(new StepExecutionStatusChanged(
                start.getId(), TaskStatus.COMPLETED, List.of(), start.getProcessId())));
    }

    private List<StepExecution> runsOf(String businessKey, String stepId) {
        return steps(businessKey).stream().filter(s -> stepId.equals(s.getStepId()) && s.isIteration()).toList();
    }

    private void groupFails() {
        worker.on("hold-room", TestWorker.succeed());
        worker.on("charge-deposit", TestWorker.succeed());
        worker.on("confirm", TestWorker.fail());
        worker.on("refund-deposit", TestWorker.succeed());
        worker.on("release-room", TestWorker.succeed());
        worker.on("offer-alternatives", TestWorker.succeed());
    }

    private void assertGroupRecoveredOnce(String businessKey) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(process(businessKey).getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("refund-deposit")).isEqualTo(1);
        assertThat(worker.invocationsOf("release-room")).isEqualTo(1);
        assertThat(worker.invocationsOf("offer-alternatives")).isEqualTo(1);
        assertThat(runsOf(businessKey, "refund-deposit")).hasSize(1);
        assertThat(runsOf(businessKey, "release-room")).hasSize(1);
    }

    @Test
    void aGroupCompensationStoredWithoutItsRunGetsItOnRedelivery() {
        groupFails();
        LostIterationWrites.arm("release-room", 1);

        tolerating(() -> createProcess("step-group", "lost-group"));
        assertThat(LostIterationWrites.failures()).isEqualTo(1);
        assertThat(process("lost-group").getStatus()).isEqualTo(ProcessStatus.RUNNING);

        redeliver("lost-group");

        assertGroupRecoveredOnce("lost-group");
    }

    @Test
    void aSagaRollbackStoredWithPartOfItsRunsGetsTheRestOnRedeliveryAndRunsNoneTwice() {
        worker.on("book-room", TestWorker.succeed());
        worker.on("pay", TestWorker.fail());
        worker.on("cancel-room", TestWorker.succeed());
        LostIterationWrites.arm("cancel-room", 2);

        tolerating(() -> createProcess("lost-runs-saga", "lost-saga", TWO_ROOMS));
        assertThat(LostIterationWrites.failures()).isEqualTo(1);

        redeliver("lost-saga");

        await().atMost(WAIT).untilAsserted(() -> assertThat(process("lost-saga").getStatus()).isEqualTo(ProcessStatus.COMPENSATED));
        assertThat(worker.invocationsOf("cancel-room")).isEqualTo(2);
        assertThat(runsOf("lost-saga", "cancel-room")).hasSize(2)
                .extracting(StepExecution::getItemIndex).containsExactlyInAnyOrder(0, 1);
    }

    @Test
    void anAbandonedBranchCleanupStoredWithoutItsRunGetsItOnRedelivery() {
        var answers = new ConcurrentHashMap<String, TestWorker.WorkerCallback>();
        worker.on("book-a", (req, cb, n) -> answers.put("A", cb));
        worker.on("book-b", (req, cb, n) -> answers.put("B", cb));
        worker.on("confirm", (req, cb, n) -> answers.put("confirm", cb));
        worker.on("cancel-b", TestWorker.succeed());
        LostIterationWrites.arm("cancel-b", 1);

        createProcess("fork-xor-race", "lost-cleanup");
        await().atMost(WAIT).untilAsserted(() -> assertThat(answers).containsKeys("A", "B"));
        answers.get("A").complete(List.of(TestWorker.var("bookingId", "A-1")));
        await().atMost(WAIT).untilAsserted(() -> assertThat(answers).containsKey("confirm"));
        tolerating(() -> answers.get("B").complete(List.of(TestWorker.var("bookingId", "B-1"))));
        assertThat(LostIterationWrites.failures()).isEqualTo(1);

        redeliver("lost-cleanup");

        await().atMost(WAIT).untilAsserted(() -> assertThat(worker.invocationsOf("cancel-b")).isEqualTo(1));
        answers.get("confirm").complete();
        await().atMost(WAIT).untilAsserted(() -> assertThat(process("lost-cleanup").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("cancel-b")).isEqualTo(1);
        assertThat(worker.invocationsOf("cancel-a")).isZero();
        assertThat(runsOf("lost-cleanup", "cancel-b")).hasSize(1);
    }

    @Test
    void aForEachStoredWithPartOfItsIterationsGetsTheRestOnRedelivery() {
        worker.on("visit", TestWorker.succeed());
        LostIterationWrites.arm("visit", 2);

        tolerating(() -> createProcess("lost-runs-foreach", "lost-foreach", TWO_ROOMS));
        assertThat(LostIterationWrites.failures()).isEqualTo(1);

        redeliver("lost-foreach");

        await().atMost(WAIT).untilAsserted(() -> assertThat(process("lost-foreach").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("visit")).isEqualTo(2);
        assertThat(runsOf("lost-foreach", "visit")).extracting(StepExecution::getItemIndex).containsExactlyInAnyOrder(0, 1);
    }

    /** The real risk of adding what is missing: an event delivered again while every run is there adds nothing. */
    @Test
    void redeliveriesWhileTheRunsAreInFlightAddNothing() {
        var held = new ConcurrentHashMap<String, TestWorker.WorkerCallback>();
        worker.on("hold-room", TestWorker.succeed());
        worker.on("charge-deposit", TestWorker.succeed());
        worker.on("confirm", TestWorker.fail());
        worker.on("refund-deposit", (req, cb, n) -> held.put("refund", cb));
        worker.on("release-room", TestWorker.succeed());
        worker.on("offer-alternatives", TestWorker.succeed());
        worker.on("visit", (req, cb, n) -> held.put("visit-" + n, cb));

        createProcess("step-group", "redeliver-group");
        createProcess("lost-runs-foreach", "redeliver-foreach", TWO_ROOMS);
        await().atMost(WAIT).untilAsserted(() -> assertThat(held).containsKeys("refund", "visit-1", "visit-2"));

        for (int i = 0; i < 3; i++) {
            redeliver("redeliver-group");
            redeliver("redeliver-foreach");
            var confirm = step("redeliver-group", "confirm");
            processDomainEventUseCase.handle(new ProcessDomainEventCommand(new StepExecutionStatusChanged(
                    confirm.getId(), TaskStatus.ERROR, List.of(), confirm.getProcessId())));
        }
        assertThat(runsOf("redeliver-group", "refund-deposit")).hasSize(1);
        assertThat(runsOf("redeliver-foreach", "visit")).hasSize(2);
        assertThat(worker.invocationsOf("refund-deposit")).isEqualTo(1);
        assertThat(worker.invocationsOf("visit")).isEqualTo(2);

        held.get("refund").complete();
        held.get("visit-1").complete();
        held.get("visit-2").complete();
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(process("redeliver-group").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
            assertThat(process("redeliver-foreach").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        });
        redeliver("redeliver-group");
        redeliver("redeliver-foreach");
        assertGroupRecoveredOnce("redeliver-group");
        assertThat(worker.invocationsOf("visit")).isEqualTo(2);
        assertThat(runsOf("redeliver-foreach", "visit")).hasSize(2);
    }
}
