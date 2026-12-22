package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Step groups and compensation fallbacks. {@code step-group}: hold-room → charge-deposit → confirm form the
 * group {@code reserve}, routed to offer-alternatives on error; release-room (hold-room's compensation) has a
 * fallback, release-by-hand. {@code step-group-timeout}: the group times out after a second and routes to
 * escalate. {@code compensation-fallback}: a whole-process rollback whose refund falls back to refund-by-hand.
 */
class StepGroupE2eTest extends AbstractE2eTest {

    @Test
    void aGroupThatSucceedsRunsNoCompensationAndNoRoute() {
        worker.on("hold-room", TestWorker.succeed());
        worker.on("charge-deposit", TestWorker.succeed());
        worker.on("confirm", TestWorker.succeed());

        createProcess("step-group", "grp-ok");

        assertThat(process("grp-ok").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(step("grp-ok", "done").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(worker.invocationsOf("release-room")).isZero();
        assertThat(worker.invocationsOf("refund-deposit")).isZero();
        assertThat(worker.invocationsOf("offer-alternatives")).isZero();
        assertThat(step("grp-ok", "offer-alternatives").getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
    }

    @Test
    void aFailureInTheGroupCompensatesWhatItCompletedNewestFirstThenRoutesOn() {
        worker.on("hold-room", TestWorker.succeed());
        worker.on("charge-deposit", TestWorker.succeed());
        worker.on("confirm", TestWorker.fail());
        worker.on("refund-deposit", TestWorker.succeed());
        worker.on("release-room", TestWorker.succeed());
        worker.on("offer-alternatives", TestWorker.succeed());

        createProcess("step-group", "grp-err");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("grp-err").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(step("grp-err", "confirm").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        // The group's completed steps were undone, the latest first…
        assertThat(step("grp-err", "refund-deposit").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(step("grp-err", "release-room").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(step("grp-err", "refund-deposit").getFinishedAt())
                .isBeforeOrEqualTo(step("grp-err", "release-room").getStartedAt());
        // …then the flow went on at the group's route, and the process ended there: the failure was handled.
        assertThat(step("grp-err", "offer-alternatives").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(step("grp-err", "offer-alternatives").getStartedAt())
                .isAfterOrEqualTo(step("grp-err", "release-room").getFinishedAt());
        assertThat(step("grp-err", "alternatives-offered").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(step("grp-err", "done").getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
        assertThat(worker.invocationsOf("release-by-hand")).isZero();
    }

    @Test
    void aFailureBeforeAnythingCompletedRoutesOnAtOnce() {
        worker.on("hold-room", TestWorker.fail());
        worker.on("offer-alternatives", TestWorker.succeed());

        createProcess("step-group", "grp-first");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("grp-first").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("release-room")).isZero();
        assertThat(worker.invocationsOf("charge-deposit")).isZero();
        assertThat(step("grp-first", "charge-deposit").getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
        assertThat(step("grp-first", "offer-alternatives").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
    }

    @Test
    void aCompensationThatFailsRunsItsFallbackAndTheGroupStillRoutesOn() {
        worker.on("hold-room", TestWorker.succeed());
        worker.on("charge-deposit", TestWorker.succeed());
        worker.on("confirm", TestWorker.fail());
        worker.on("refund-deposit", TestWorker.succeed());
        worker.on("release-room", TestWorker.fail());
        worker.on("release-by-hand", TestWorker.succeed());
        worker.on("offer-alternatives", TestWorker.succeed());

        createProcess("step-group", "grp-fallback");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("grp-fallback").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(step("grp-fallback", "release-room").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(step("grp-fallback", "release-by-hand").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(step("grp-fallback", "offer-alternatives").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
    }

    @Test
    void aFallbackThatFailsTooStopsTheRollbackAsAFailedCompensation() {
        worker.on("hold-room", TestWorker.succeed());
        worker.on("charge-deposit", TestWorker.succeed());
        worker.on("confirm", TestWorker.fail());
        worker.on("refund-deposit", TestWorker.succeed());
        worker.on("release-room", TestWorker.fail());
        worker.on("release-by-hand", TestWorker.fail());

        createProcess("step-group", "grp-stuck");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("grp-stuck").getStatus()).isEqualTo(ProcessStatus.COMPENSATION_FAILED));
        assertThat(worker.invocationsOf("offer-alternatives")).isZero();
    }

    @Test
    void theGroupsOwnTimeoutCompensatesAndRoutesToOnTimeoutWithoutRetrying() {
        worker.on("hold-room", TestWorker.succeed());
        worker.on("ask-supplier", TestWorker.deferForever());
        worker.on("release-room", TestWorker.succeed());
        worker.on("escalate", TestWorker.succeed());

        createProcess("step-group-timeout", "grp-timeout");

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(process("grp-timeout").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        // Timed out by the group: no retry was spent on it, although the step allows two.
        assertThat(step("grp-timeout", "ask-supplier").getStatus()).isEqualTo(StepExecutionStatus.TIMEOUT);
        assertThat(worker.invocationsOf("ask-supplier")).isEqualTo(1);
        assertThat(step("grp-timeout", "release-room").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(step("grp-timeout", "escalate").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(worker.invocationsOf("offer-alternatives")).isZero();
    }

    @Test
    void aWholeProcessRollbackRunsTheFallbackOfAFailedCompensationAndEndsCompensated() {
        worker.on("charge", TestWorker.succeed());
        worker.on("ship", TestWorker.fail());
        worker.on("refund", TestWorker.fail());
        worker.on("refund-by-hand", TestWorker.succeed());

        createProcess("compensation-fallback", "fb-1");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("fb-1").getStatus()).isEqualTo(ProcessStatus.COMPENSATED));
        assertThat(step("fb-1", "refund").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(step("fb-1", "refund-by-hand").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
    }
}
