package com.example.series;

import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * Season 2, deep dive 4 — START and END ({@code date-change}): one way in, two ends, and an END that rolls the stay
 * back on the guest's own decision. The workers answer as StartEndHandlers does.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesStartEndTest {

    private static final Map<String, Object> ALBA = Map.of("guest", "Alba Ruiz", "room", "214");

    private static void workers(WorkflowTestRuntime runtime) {
        runtime.whenStep("hold-new-dates").thenComplete(Map.of("holdId", "HOLD-214"));
        runtime.whenStep("charge-difference").thenComplete(Map.of("chargeId", "PAY-214"));
        runtime.whenStep("release-new-dates").thenComplete(Map.of("done", "released HOLD-214"));
        runtime.whenStep("refund-difference").thenComplete(Map.of("done", "refunded PAY-214"));
    }

    @Test
    void aGuestWhoAcceptsGetsTheNewDates(WorkflowTestRuntime runtime) {
        workers(runtime);
        var p = runtime.start("date-change", "DATES-T1", ALBA);
        assertThat(p).isRunning().hasPassedSteps("start", "hold-new-dates", "charge-difference");
        runtime.sendMessage("guest-answered", "DATES-T1", Map.of("answer", "accept"));
        assertThat(runtime.process("DATES-T1")).isCompleted().hasPassedSteps("dates-changed")
                .hasNotPassedSteps("kept-original", "release-new-dates", "refund-difference");
    }

    @Test
    void aGuestWhoKeepsTheOriginalDatesGetsEverythingUndone(WorkflowTestRuntime runtime) {
        workers(runtime);
        runtime.start("date-change", "DATES-T2", ALBA);
        runtime.sendMessage("guest-answered", "DATES-T2", Map.of("answer", "keep"));
        assertThat(runtime.process("DATES-T2")).isCompensated()
                .hasPassedSteps("kept-original", "refund-difference", "release-new-dates")
                .hasNotPassedSteps("dates-changed");
    }
}
