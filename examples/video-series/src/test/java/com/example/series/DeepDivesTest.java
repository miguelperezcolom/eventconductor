package com.example.series;

import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.TaskOutcome;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Season 2, "EventConductor deep dives" — the three definitions of batch 1: step inputs and outputs
 * (take-deposit), ACTION with retries (room-key) and CHOICE (late-checkout).
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesTest {

    @Test
    void theDepositWorkerGetsOnlyItsInputAndOnlyTheOutputReachesTheProcess(WorkflowTestRuntime runtime) {
        var sent = new AtomicReference<Map<String, String>>();
        runtime.whenStep("charge").thenAnswer(invocation -> {
            sent.set(invocation.variables());
            return TaskOutcome.complete(Map.of("id", "PAY-1", "status", "CAPTURED", "providerTrace", "auth=0042"));
        });
        var p = runtime.start("take-deposit", "DEP-T1", Map.of("guest", "Alba Ruiz", "cardNumber", "4111 1111 1111 1111",
                "booking", Map.of("deposit", 120, "room", "214")));
        assertThat(p).isCompleted().hasPassedSteps("charge", "deposit-taken")
                .hasVariable("depositId", "PAY-1").hasVariable("depositTakenAt")
                .doesNotHaveVariable("status").doesNotHaveVariable("providerTrace");
        assertThat(sent.get()).containsOnlyKeys("amount", "currency", "reference")
                .containsEntry("currency", "EUR").containsEntry("reference", "Booking DEP-T1");
    }

    @Test
    void aBusyKeyEncoderIsRetriedAndTheKeyIsIssued(WorkflowTestRuntime runtime) {
        runtime.whenStep("encode-key").thenAnswer(invocation -> invocation.attempt() != null && invocation.attempt() <= 2
                ? TaskOutcome.fail("ENCODER_BUSY", true)
                : TaskOutcome.complete(Map.of("keyId", "KEY-305")));
        runtime.whenStep("send-key").thenComplete(Map.of("sentTo", "Bruno Costa"));
        var p = runtime.start("room-key", "KEY-T1", Map.of("guest", "Bruno Costa", "room", "305"));
        runtime.advanceTime(java.time.Duration.ofSeconds(5));     // past both backoff pauses
        assertThat(p).isCompleted().hasPassedSteps("encode-key", "send-key", "key-issued").hasVariable("keyId", "KEY-305");
    }

    private static void answers(WorkflowTestRuntime runtime) {
        runtime.whenStep("free-late-checkout").thenComplete(Map.of("answer", "free"));
        runtime.whenStep("paid-late-checkout").thenComplete(Map.of("answer", "paid"));
        runtime.whenStep("suggest-luggage").thenComplete(Map.of("answer", "luggage"));
    }

    @Test
    void aGoldGuestGetsTheMostSpecificWay(WorkflowTestRuntime runtime) {
        answers(runtime);
        var p = runtime.start("late-checkout", "LATE-T1", Map.of("guest", "Ana", "tier", "gold", "hours", 2));
        assertThat(p).isCompleted().hasPassedSteps("decide", "free-late-checkout", "answered", "done")
                .hasNotPassedSteps("paid-late-checkout", "suggest-luggage").hasVariable("answer", "free");
    }

    @Test
    void aShortStayIsOfferedForAFee(WorkflowTestRuntime runtime) {
        answers(runtime);
        var p = runtime.start("late-checkout", "LATE-T2", Map.of("guest", "Ben", "tier", "silver", "hours", 2));
        assertThat(p).isCompleted().hasPassedSteps("paid-late-checkout", "answered", "done").hasVariable("answer", "paid");
    }

    @Test
    void nothingMatchesSoTheDefaultAnswers(WorkflowTestRuntime runtime) {
        answers(runtime);
        var p = runtime.start("late-checkout", "LATE-T3", Map.of("guest", "Cy", "tier", "silver", "hours", 5));
        assertThat(p).isCompleted().hasPassedSteps("suggest-luggage", "answered", "done").hasVariable("answer", "luggage");
    }
}
