package com.example.series;

import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * Season 2, deep dive 9 — Workers II (door-card): the door card is activated, then the guest is texted; until the
 * card is activated, the text waits. Where the handler runs (embedded or door-worker/ over HTTP) is the host's
 * business, not the definition's. The handler itself: com.example.doors.DoorTasksTest.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesDoorsTest {

    private static final Map<String, Object> INES = Map.of("guest", "Ines Duarte", "room", "214", "nights", "3");

    @Test
    void theCardIsActivatedAndThenTheGuestIsTexted(WorkflowTestRuntime runtime) {
        runtime.whenStep("activate-door-card").thenComplete(Map.of("doorCard", "214, 3 nights", "programmedBy", "door-worker"));
        runtime.whenStep("text-the-guest").thenComplete(Map.of("textedTo", "Ines Duarte"));
        var p = runtime.start("door-card", "DOOR-T1", INES);
        assertThat(p).isCompleted().hasPassedSteps("activate-door-card", "text-the-guest", "card-ready")
                .hasVariable("doorCard", "214, 3 nights").hasVariable("programmedBy", "door-worker");
    }

    @Test
    void aLockSystemThatCannotBeReachedLeavesTheGuestUntexted(WorkflowTestRuntime runtime) {
        runtime.whenStep("activate-door-card").thenFail("LOCKS_OFFLINE", false);
        var p = runtime.start("door-card", "DOOR-T2", INES);
        assertThat(p).isFailed().hasStepStatus("activate-door-card", StepExecutionStatus.ERROR).hasNotPassedSteps("text-the-guest");
    }
}
