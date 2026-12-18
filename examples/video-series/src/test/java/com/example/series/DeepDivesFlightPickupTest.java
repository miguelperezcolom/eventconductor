package com.example.series;

import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.ZoneId;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * Season 2, deep dive 11 — WAIT_FOR_MESSAGE (flight-pickup): one landing message resumes every guest on the flight
 * and brings the gate; a message nobody waits for is not kept; no landing by the deadline calls the guest.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesFlightPickupTest {

    private static String landing(WorkflowTestRuntime runtime, Duration fromNow) {
        return runtime.now().plus(fromNow).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString();
    }

    @Test
    void oneLandingResumesEveryGuestOnTheFlight(WorkflowTestRuntime runtime) {
        runtime.whenStep("send-driver").thenComplete(Map.of("driver", "At gate B12"));
        var ana = runtime.start("flight-pickup", "PICKUP-T1",
                Map.of("guest", "Ana Silva", "flight", "IB3170", "scheduledLanding", landing(runtime, Duration.ofHours(1))));
        var leo = runtime.start("flight-pickup", "PICKUP-T2",
                Map.of("guest", "Leo Marin", "flight", "IB3170", "scheduledLanding", landing(runtime, Duration.ofHours(1))));
        assertThat(ana).hasNotPassedSteps("wait-landing", "send-driver");

        runtime.sendMessage("flight-landed", "IB3170", Map.of("gate", "B12"));

        assertThat(ana).isCompleted().hasPassedSteps("wait-landing", "send-driver").hasNotPassedSteps("call-guest")
                .hasVariable("gate", "B12").hasVariable("driver", "At gate B12");
        assertThat(leo).isCompleted().hasPassedSteps("send-driver").hasVariable("gate", "B12");
    }

    @Test
    void aMessageThatArrivesBeforeAnyoneWaitsIsNotKept(WorkflowTestRuntime runtime) {
        runtime.whenStep("send-driver").thenComplete(Map.of("driver", "At gate C3"));
        runtime.sendMessage("flight-landed", "AF1048", Map.of("gate", "C3"));
        var p = runtime.start("flight-pickup", "PICKUP-T3",
                Map.of("guest", "Eva Klein", "flight", "AF1048", "scheduledLanding", landing(runtime, Duration.ofHours(1))));
        assertThat(p).hasNotPassedSteps("wait-landing", "send-driver");

        runtime.sendMessage("flight-landed", "AF1048", Map.of("gate", "C3"));
        assertThat(p).isCompleted().hasVariable("gate", "C3");
    }

    @Test
    void noLandingByTheDeadlineCallsTheGuestAndCancelsNothing(WorkflowTestRuntime runtime) {
        runtime.whenStep("call-guest").thenComplete(Map.of("frontDesk", "Call Tom Weber"));
        var p = runtime.start("flight-pickup", "PICKUP-T4",
                Map.of("guest", "Tom Weber", "flight", "LH1122", "scheduledLanding", landing(runtime, Duration.ofMinutes(30))));
        assertThat(p).hasNotPassedSteps("call-guest");

        runtime.advanceTime(Duration.ofHours(3));

        assertThat(p).isCompleted().hasPassedSteps("call-guest").hasNotPassedSteps("send-driver")
                .hasVariable("frontDesk", "Call Tom Weber");
    }
}
