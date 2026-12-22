package com.example.series;

import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * Chapter 15 — a step group: hold, deposit and confirmation fail as one. A failure undoes what of the group was
 * done and the booking goes on at offer-alternatives; a refund that bounces is done by hand instead.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class ReserveStayTest {

    /** Every worker completes, as in a normal day; a test makes the one it is about fail. */
    private static void stubs(WorkflowTestRuntime runtime, String... failing) {
        var fails = java.util.Set.of(failing);
        for (var task : new String[] {"hold-room", "charge-deposit", "confirm-stay", "release-hold", "refund-deposit",
                "refund-by-hand", "offer-alternatives", "ask-front-desk"}) {
            if (fails.contains(task)) {
                runtime.whenStep(task).thenFail("BUSINESS_FAILURE", false);
            } else {
                runtime.whenStep(task).thenComplete();
            }
        }
    }

    @Test
    void aConfirmedStayIsReserved(WorkflowTestRuntime runtime) {
        stubs(runtime);
        var stay = runtime.start("reserve-stay", "STAY-T1", Map.of("guest", "Ana", "room", "double", "card", "visa", "deposit", 120));
        assertThat(stay).isCompleted().hasPassedSteps("hold-room", "charge-deposit", "confirm-stay", "reserved")
                .hasNoCompensations().hasNotPassedSteps("offer-alternatives");
    }

    @Test
    void aRoomTheHotelCannotConfirmUndoesTheGroupAndOffersAlternatives(WorkflowTestRuntime runtime) {
        stubs(runtime, "confirm-stay");
        var stay = runtime.start("reserve-stay", "STAY-T2", Map.of("guest", "Bea", "room", "sea-view", "card", "visa", "deposit", 120));
        assertThat(stay).isCompleted()
                .hasStepStatus("confirm-stay", StepExecutionStatus.ERROR)
                .hasCompensated("charge-deposit", "hold-room")
                .hasPassedSteps("offer-alternatives", "alternatives-offered")
                .hasNotPassedSteps("reserved", "refund-by-hand");
    }

    @Test
    void aRefundThatBouncesIsDoneByHandAndTheFlowGoesOn(WorkflowTestRuntime runtime) {
        stubs(runtime, "confirm-stay", "refund-deposit");
        var stay = runtime.start("reserve-stay", "STAY-T3", Map.of("guest", "Carl", "room", "sea-view", "card", "closed", "deposit", 120));
        assertThat(stay).isCompleted()
                .hasStepStatus("refund-deposit", StepExecutionStatus.ERROR)
                .hasPassedSteps("refund-by-hand", "release-hold", "offer-alternatives", "alternatives-offered")
                .hasNotPassedSteps("reserved");
    }
}
