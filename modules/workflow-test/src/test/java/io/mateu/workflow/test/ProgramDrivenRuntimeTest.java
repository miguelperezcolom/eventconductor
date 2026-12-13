package io.mateu.workflow.test;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a program driving the runtime itself — the local runner — uses besides a test's API: what waits for an
 * answer, what falls due next, a process by id, a scenario started and checked in two goes, live built-in calls.
 */
@EventConductorTest
class ProgramDrivenRuntimeTest {

    @Test
    void whatWaitsForAnAnswerIsListedAndAnsweredThroughItsProcess(WorkflowTestRuntime runtime) {
        runtime.begin();
        var process = runtime.start("approval", "WAIT-1", Map.of());

        var waiting = runtime.waitingTasks(process);
        assertThat(waiting).singleElement().satisfies(task -> {
            assertThat(task.stepId()).isEqualTo("approve");
            assertThat(task.isUserTask()).isTrue();
            assertThat(task.processId()).isEqualTo(process.id());
            assertThat(task.attempt()).isEqualTo(1);
            assertThat(task.variable("formId")).isEqualTo("approval-form");
        });
        assertThat(runtime.waitingTasks()).containsAll(waiting);

        var owner = runtime.processById(waiting.getFirst().processId());
        assertThat(owner.businessKey()).isEqualTo("WAIT-1");
        runtime.completeUserTask(owner, "approve", Map.of("approved", true));

        assertThat(runtime.waitingTasks(process)).singleElement()
                .satisfies(task -> assertThat(task.isUserTask()).isFalse());
    }

    @Test
    void theNextDueMomentIsWhereTheClockMustGoForTheProcessToMoveOn(WorkflowTestRuntime runtime) {
        runtime.whenTask("supplier").thenTimeout();
        var process = runtime.start("slow-supplier", "DUE-1", Map.of());
        var start = runtime.now();

        var next = runtime.nextDueMoment();

        assertThat(next).isPresent();
        assertThat(Duration.between(start, next.get())).isBetween(Duration.ofMinutes(59), Duration.ofMinutes(61));
        runtime.advanceTimeTo(next.get());
        runtime.advanceTimeTo(runtime.nextDueMoment().orElseThrow());
        assertThat(process).hasStatus(io.mateu.workflow.domain.aggregates.ProcessStatus.ERROR);
        // (What is due after it is the cron starts of this context's other definitions; a local run has none.)
    }

    @Test
    void aScenarioCanBeStartedAndCheckedInTwoGoes(WorkflowTestRuntime runtime) {
        var scenario = Scenario.parse("""
                workflow: approval
                then:
                  - completeUserTask: { step: approve, values: { approved: true } }
                expect:
                  status: COMPLETED
                """, "inline").getFirst();

        var process = runtime.startScenario(scenario);
        assertThat(process).isRunning();
        assertThatThrownBy(() -> runtime.checkExpectations(scenario, process)).isInstanceOf(AssertionError.class);

        runtime.completeTask(process, "notify");
        runtime.checkExpectations(scenario, process);
    }

    @Test
    void liveBuiltInCallsNothingServesFailAndSaySo(WorkflowTestRuntime runtime) {
        runtime.liveCalls(true);
        try {
            var process = runtime.start("http-charge", "LIVE-1", Map.of("bookingId", "B-1", "amount", 10));

            assertThat(process).hasStatus(io.mateu.workflow.domain.aggregates.ProcessStatus.ERROR);
            assertThat(runtime.invocationsOf("charge")).hasSize(1);
        } finally {
            runtime.liveCalls(false);
        }
    }

    @Test
    void liveBuiltInCallsStillTakeTheirStubs(WorkflowTestRuntime runtime) {
        runtime.liveCalls(true);
        try {
            runtime.whenHttpCall("charge").thenRespond(201, "{\"id\": \"ch_1\"}");

            var process = runtime.start("http-charge", "LIVE-2", Map.of("bookingId", "B-2", "amount", 10));

            assertThat(process).isCompleted().hasVariable("chargeId", "ch_1");
        } finally {
            runtime.liveCalls(false);
        }
    }
}
