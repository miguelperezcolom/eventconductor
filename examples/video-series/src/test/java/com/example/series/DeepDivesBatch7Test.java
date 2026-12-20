package com.example.series;

import com.example.series.workers.LastSuiteHandlers;
import com.example.series.workers.RoomSetupHandlers;
import com.example.series.workers.SpaVisitHandlers;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestApplication;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * Season 2, deep dives 19 to 22 — DYNAMIC (room-setup: the worker plans the steps), LOCK and UNLOCK (last-suite: the
 * second booking waits, then finds none left) and CONTINUE_AS_NEW (member-account: one run per month),
 * and the four relations (spa-visit), with the app's real handlers.
 */
@EventConductorTest(classes = {WorkflowTestApplication.class, RoomSetupHandlers.class, LastSuiteHandlers.class,
        SpaVisitHandlers.class},
        properties = SeriesTests.NO_CRON)
class DeepDivesBatch7Test {

    @Test
    void thePlanBecomesStepsOfThisProcess(WorkflowTestRuntime runtime) {
        var process = runtime.start("room-setup", "SETUP-T1",
                Map.of("guest", "Ana", "room", "305", "extras", List.of("cot", "flowers")));

        assertThat(process).isCompleted()
                .hasPassedSteps("plan-room", "cot", "check-cot", "flowers", "all-set", "tell-reception")
                .hasVariable("reception", "Room 305 is ready for Ana");
    }

    @Test
    void aPlanPastTheBudgetIsRefusedAsAWhole(WorkflowTestRuntime runtime) {
        var process = runtime.start("room-setup", "SETUP-T2", Map.of("guest", "Leo", "room", "306",
                "extras", List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j")));

        assertThat(process).isFailed();
        org.assertj.core.api.Assertions.assertThat(process.variables()).doesNotContainKey("lastDone");
    }

    @Test
    void theSecondBookingWaitsForTheFirstAndReadsTheCountAsItIs(WorkflowTestRuntime runtime) {
        var ana = runtime.start("last-suite", "SUITE-T1", Map.of("guest", "Ana", "roomType", "suite-t"));
        var leo = runtime.start("last-suite", "SUITE-T2", Map.of("guest", "Leo", "roomType", "suite-t"));
        var eva = runtime.start("last-suite", "SUITE-T3", Map.of("guest", "Eva", "roomType", "double-t"));

        assertThat(ana).isWaitingAt("card-held");
        assertThat(leo).hasStepStatus("lock-type", StepExecutionStatus.WAITING_ON_LOCK);
        assertThat(eva).isWaitingAt("card-held");

        runtime.sendMessage("card-held", "SUITE-T1", Map.of());

        assertThat(ana).isCompleted().hasPassedSteps("booked").hasVariable("bookedRoom", "suite-t-1");
        assertThat(leo).isCompleted().hasPassedSteps("offered").hasNotPassedSteps("take-room");
    }

    @Test
    void everyMonthIsARunOfItsOwn(WorkflowTestRuntime runtime) {
        runtime.whenStep("add-points").thenComplete(Map.of("points", 120));

        var january = runtime.start("member-account", "ACCOUNT-T1",
                Map.of("member", "M-T7", "month", 1, "active", true, "lastMail", "welcome"));
        assertThat(january).isWaitingAt("month-closed");
        runtime.sendMessage("month-closed", "M-T7", Map.of());
        assertThat(january).isCompleted();

        var february = runtime.process("ACCOUNT-T1");
        assertThat(february).isWaitingAt("month-closed").hasVariable("month", 2).hasVariable("points", 120);
        org.assertj.core.api.Assertions.assertThat(february.variables()).doesNotContainKey("lastMail");

        runtime.sendMessage("month-closed", "M-T7", Map.of("active", false));
        assertThat(february).isCompleted().hasPassedSteps("account-closed");
    }

    private static Map<String, Object> visit(WorkflowTestRuntime runtime, String treatment) {
        return Map.of("guest", "Ana", "treatment", treatment, "answerBy", runtime.now().plusHours(2).toString());
    }

    @Test
    void anotherTimeLoopsBackAndAYesConfirms(WorkflowTestRuntime runtime) {
        var process = runtime.start("spa-visit", "SPA-T1", visit(runtime, "massage"));
        runtime.sendMessage("spa-answer", "SPA-T1", Map.of("answer", "another"));
        assertThat(process).isWaitingAt("guest-answer").hasVariable("time", "12:00");
        runtime.sendMessage("spa-answer", "SPA-T1", Map.of("answer", "yes"));

        assertThat(process).isCompleted().hasPassedSteps("confirmed").hasVariable("confirmation", "massage at 12:00")
                .hasNotPassedSteps("phone-guest", "free-therapist");
    }

    @Test
    void aVisitThatCannotBeConfirmedFreesTheTherapist(WorkflowTestRuntime runtime) {
        var process = runtime.start("spa-visit", "SPA-T2", visit(runtime, "hot stones"));
        runtime.sendMessage("spa-answer", "SPA-T2", Map.of("answer", "yes"));

        assertThat(process).hasPassedSteps("free-therapist").hasVariable("therapist", "free again");
        org.assertj.core.api.Assertions.assertThat(process.status().name()).isEqualTo("COMPENSATED");
    }

    @Test
    void noAnswerInTimeGoesToAPerson(WorkflowTestRuntime runtime) {
        var process = runtime.start("spa-visit", "SPA-T3", visit(runtime, "massage"));
        runtime.advanceTime(Duration.ofHours(3));

        assertThat(process).isCompleted().hasPassedSteps("phone-guest").hasNotPassedSteps("hold-therapist");
    }
}
