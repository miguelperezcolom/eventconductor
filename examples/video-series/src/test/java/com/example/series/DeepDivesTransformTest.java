package com.example.series;

import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/** Season 2, deep dive 12 — TRANSFORM (welcome-message): the welcome is written in the engine, all or nothing. */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesTransformTest {

    private static Map<String, Object> booking(String guest, String room, String tier) {
        var booking = new java.util.HashMap<String, Object>(Map.of("guest", guest, "tier", tier,
                "arrival", "2026-12-19T14:30:00Z",
                "extras", "[{\"name\": \"Breakfast\", \"price\": 18, \"nights\": 3},"
                        + " {\"name\": \"Parking\", \"price\": 12, \"nights\": 3}]"));
        if (room != null) {
            booking.put("room", room);
        }
        return booking;
    }

    @Test
    void theWelcomeIsShapedWithoutAWorkerAndTheRawBookingIsDropped(WorkflowTestRuntime runtime) {
        runtime.whenStep("send-welcome").thenComplete(Map.of("sentTo", "Alba Ruiz"));
        var p = runtime.start("welcome-message", "WELCOME-T1", booking("Alba Ruiz", "214", "gold"));
        assertThat(p).isCompleted().hasPassedSteps("write-welcome", "send-welcome", "welcomed")
                .hasVariable("greeting", "Welcome, Alba. Room 214 is ready for you.")
                .hasVariable("arrivesAt", "Sat 19 Dec, 15:30")
                .hasVariable("perks", "[\"late checkout\",\"spa\",\"welcome drink\"]")
                .hasVariable("extrasTotal", "90")
                .hasVariable("roomNumber", "214").doesNotHaveVariable("extras");
    }

    @Test
    void aMissingRoomFailsTheStepAndWritesNothing(WorkflowTestRuntime runtime) {
        var p = runtime.start("welcome-message", "WELCOME-T2", booking("Tom Weber", null, "silver"));
        assertThat(p).isFailed().hasStepStatus("write-welcome", io.mateu.workflow.domain.aggregates.StepExecutionStatus.ERROR)
                .hasNotPassedSteps("send-welcome").doesNotHaveVariable("greeting").hasVariable("extras");
    }
}
