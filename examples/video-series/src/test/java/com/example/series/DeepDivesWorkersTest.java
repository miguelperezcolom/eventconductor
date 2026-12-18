package com.example.series;

import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.TaskOutcome;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Season 2, deep dive 8 — Workers I (checkout-extras): a lost answer is retried and charged once; a declined card is
 * a business answer, not retried. The handler itself: CheckoutTasksTest.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesWorkersTest {

    private static final Map<String, Object> CLARA = Map.of("guest", "Clara Novak", "room", "412", "card", "visa-4242", "amount", "64.50");

    @Test
    void aLostAnswerIsRetriedAndTheExtrasAreSettled(WorkflowTestRuntime runtime) {
        runtime.whenStep("charge-extras").thenAnswer(invocation -> invocation.attempt() != null && invocation.attempt() <= 1
                ? TaskOutcome.fail("NO_ANSWER", true)
                : TaskOutcome.complete(Map.of("chargeId", "CH-1001")));
        runtime.whenStep("email-receipt").thenComplete(Map.of("receiptSentTo", "Clara Novak"));
        var p = runtime.start("checkout-extras", "OUT-T1", CLARA);
        runtime.advanceTime(Duration.ofSeconds(5));     // past the backoff pause
        assertThat(p).isCompleted().hasPassedSteps("charge-extras", "email-receipt", "settled").hasVariable("chargeId", "CH-1001");
    }

    @Test
    void aDeclinedCardFailsTheStepAtOnce(WorkflowTestRuntime runtime) {
        runtime.whenStep("charge-extras").thenFail("CARD_DECLINED", false);
        var p = runtime.start("checkout-extras", "OUT-T2", Map.of("guest", "Tom Weber", "room", "118", "card", "visa-0002", "amount", "38.00"));
        runtime.advanceTime(Duration.ofSeconds(5));
        assertThat(p).isFailed().hasStepStatus("charge-extras", StepExecutionStatus.ERROR).hasNotPassedSteps("email-receipt");
        assertThat(runtime.invocationsOf("charge-extras")).hasSize(1);
    }
}
