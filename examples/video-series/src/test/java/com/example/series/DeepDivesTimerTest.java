package com.example.series;

import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * Deep dive 10 — TIMER (pre-arrival): a moment computed from the booking (three days before arrival), then a
 * duration (a day to pay, 20 seconds in the series app). A booking made too late fires the first timer at once.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesTimerTest {

    private static void workers(WorkflowTestRuntime runtime) {
        runtime.whenStep("remind-balance").thenComplete(Map.of("remindedTo", "Marta Ruiz"));
        runtime.whenStep("check-balance").thenComplete(Map.of("balance", "paid"));
    }

    /** The arrival `days` from now, on the hotel's clock (the definition's `zone`), whatever zone the test runs in. */
    private static LocalDateTime arrivalIn(WorkflowTestRuntime runtime, int days) {
        return LocalDateTime.ofInstant(runtime.clock().instant(), ZoneId.of("Europe/Madrid")).plusDays(days).withNano(0);
    }

    @Test
    void theReminderWaitsForThreeDaysBeforeArrivalThenADayToPay(WorkflowTestRuntime runtime) {
        workers(runtime);
        var arrival = arrivalIn(runtime, 10);
        var p = runtime.start("pre-arrival", "ARR-T1", Map.of("guest", "Marta Ruiz", "arrival", arrival.toString()));
        assertThat(p).isWaitingAt("three-days-before").hasNotPassedSteps("remind-balance");

        runtime.advanceTime(Duration.ofDays(6));                 // still four days to go
        assertThat(p).isWaitingAt("three-days-before");

        runtime.advanceTime(Duration.ofDays(1).plusSeconds(5));  // three days before arrival
        assertThat(p).isWaitingAt("day-to-pay").hasPassedSteps("remind-balance");

        runtime.advanceTime(Duration.ofSeconds(30));
        assertThat(p).isCompleted().hasPassedSteps("check-balance", "done").hasVariable("balance", "paid");
    }

    @Test
    void aBookingMadeTooLateIsRemindedAtOnce(WorkflowTestRuntime runtime) {
        workers(runtime);
        var arrival = arrivalIn(runtime, 2);
        var p = runtime.start("pre-arrival", "ARR-T2", Map.of("guest", "Jonas Berg", "arrival", arrival.toString()));
        runtime.advanceTime(Duration.ofSeconds(1));              // the scheduler's next tick: no three days to wait
        assertThat(p).isWaitingAt("day-to-pay").hasPassedSteps("three-days-before", "remind-balance");
    }
}
