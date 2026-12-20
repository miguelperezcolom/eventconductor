package com.example.series;

import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * Season 2, deep dive 7 — incidents: a booking guaranteed with the guest's card (card-guarantee), and a tour group's
 * guarantee run as a child of group-guarantee. A failed guarantee stops the run; nothing cancels the booking.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesIncidentsTest {

    @Test
    void aGuaranteedCardIsConfirmedToTheGuest(WorkflowTestRuntime runtime) {
        runtime.whenStep("guarantee-card").thenComplete(Map.of("guaranteeId", "GUA-1001"));
        runtime.whenStep("confirm-card").thenComplete(Map.of("confirmedTo", "Ana"));
        var p = runtime.start("card-guarantee", "GUAR-T1", Map.of("guest", "Ana", "booking", "GUAR-T1", "card", "**** 4242"));
        assertThat(p).isCompleted().hasPassedSteps("guarantee-card", "confirm-card", "guaranteed")
                .hasVariable("guaranteeId", "GUA-1001");
    }

    @Test
    void anOutageOutlastsTheRetriesAndTheRunWaitsForAnOperator(WorkflowTestRuntime runtime) {
        runtime.whenStep("guarantee-card").thenFail("Payment provider unavailable (HTTP 503) for booking GUAR-T2", true);
        runtime.whenStep("confirm-card").thenComplete();
        var p = runtime.start("card-guarantee", "GUAR-T2", Map.of("guest", "Ben", "booking", "GUAR-T2", "card", "**** 4242"));
        runtime.advanceTime(Duration.ofSeconds(10));     // past every backoff pause
        assertThat(p).isFailed().hasStepStatus("guarantee-card", StepExecutionStatus.ERROR)
                .hasNotPassedSteps("confirm-card", "guaranteed");
    }

    @Test
    void aTourGroupIsGuaranteedByAChildRun(WorkflowTestRuntime runtime) {
        runtime.whenStep("guarantee-card").thenComplete(Map.of("guaranteeId", "GUA-1002"));
        runtime.whenStep("confirm-card").thenComplete();
        runtime.whenStep("confirm-group").thenComplete(Map.of("confirmedTo", "Sunway Tours"));
        var p = runtime.start("group-guarantee", "GROUP-T1", Map.of("guest", "Sunway Tours", "booking", "GROUP-T1", "card", "**** 4242"));
        assertThat(p).isCompleted().hasPassedSteps("guarantee-group", "confirm-group", "group-guaranteed");
    }

    @Test
    void aDeclinedCardFailsTheChildAndTheStepThatStartedIt(WorkflowTestRuntime runtime) {
        runtime.whenStep("guarantee-card").thenFail("CARD_DECLINED", false);
        runtime.whenStep("confirm-group").thenComplete();
        var p = runtime.start("group-guarantee", "GROUP-T2", Map.of("guest", "Sunway Tours", "booking", "GROUP-T2", "card", "**** 0002"));
        assertThat(p).isFailed().hasStepStatus("guarantee-group", StepExecutionStatus.ERROR)
                .hasNotPassedSteps("confirm-group", "group-guaranteed");
    }
}
