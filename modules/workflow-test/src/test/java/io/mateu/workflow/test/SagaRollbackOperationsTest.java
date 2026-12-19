package io.mateu.workflow.test;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.ProcessOperationsService.ProcessStateConflictException;
import io.mateu.workflow.application.usecases.process.restart.RestartProcessCommand;
import io.mateu.workflow.application.usecases.process.restart.RestartProcessUseCase;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessUseCase;
import io.mateu.workflow.application.usecases.stepexecution.retry.RetryStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.retry.RetryStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

import java.time.Duration;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What an operator command does to a saga that is rolling back or has rolled back: the rollback is the
 * process's outcome, so nothing revives the forward flow over it, and a cancel does not relabel it.
 */
@EventConductorTest
class SagaRollbackOperationsTest {

    @Autowired ApplicationContext context;

    /** hold and charge succeed, confirm fails for good: the saga starts undoing charge, then hold. */
    private TestProcess aSagaThatFails(WorkflowTestRuntime runtime, String key) {
        runtime.whenStep("hold").thenComplete();
        runtime.whenStep("charge").thenComplete();
        runtime.whenStep("confirm").thenFail("REJECTED", false).thenComplete();
        runtime.whenStep("notify").thenComplete();
        return runtime.start("saga-linear", key, Map.of());
    }

    private ProcessOperationsService operations() {
        return context.getBean(ProcessOperationsService.class);
    }

    @Test
    void aRetryIsRefusedWhileTheRollbackIsUnderWay(WorkflowTestRuntime runtime) {
        var saga = aSagaThatFails(runtime, "rollback-retry-1");
        assertThat(saga).isFailed().hasStepStatus("refund", StepExecutionStatus.PENDING);

        assertThatThrownBy(() -> operations().retry(saga.id(), AuthorizationContext.SYSTEM))
                .isInstanceOf(ProcessStateConflictException.class).hasMessageContaining("rollback is under way");
        assertThatThrownBy(() -> operations().restart(saga.id(), AuthorizationContext.SYSTEM))
                .isInstanceOf(ProcessStateConflictException.class).hasMessageContaining("rollback is under way");
        var failed = saga.stepExecutions("confirm").getLast();
        assertThatThrownBy(() -> operations().retryStep(saga.id(), failed.id(), AuthorizationContext.SYSTEM))
                .isInstanceOf(ProcessStateConflictException.class).hasMessageContaining("rollback is under way");

        // the same commands arriving on the event path (a batch, a redelivery) change nothing either
        context.getBean(RetryProcessUseCase.class).handle(new RetryProcessCommand(saga.id()));
        context.getBean(RestartProcessUseCase.class).handle(new RestartProcessCommand(saga.id()));
        context.getBean(RetryStepExecutionUseCase.class).handle(new RetryStepExecutionCommand(failed.id()));
        runtime.runUntilIdle();
        assertThat(saga).isFailed().hasStepStatus("refund", StepExecutionStatus.PENDING);

        runtime.completeTask(saga, "refund");
        runtime.completeTask(saga, "release");

        assertThat(saga).isCompensated().hasCompensatedInOrder("charge", "hold");
        assertThat(runtime.invocationsOf("confirm")).hasSize(1);
        assertThat(runtime.invocationsOf("notify")).isEmpty();
    }

    @Test
    void aCompensatedProcessIsNeitherCancelledNorRevived(WorkflowTestRuntime runtime) {
        runtime.whenStep("refund").thenComplete();
        runtime.whenStep("release").thenComplete();
        var saga = aSagaThatFails(runtime, "rollback-sticky-1");
        assertThat(saga).isCompensated();

        runtime.cancel(saga);
        assertThat(saga).isCompensated();

        assertThatThrownBy(() -> operations().cancel(saga.id(), AuthorizationContext.SYSTEM))
                .isInstanceOf(ProcessStateConflictException.class);
        assertThatThrownBy(() -> operations().retry(saga.id(), AuthorizationContext.SYSTEM))
                .isInstanceOf(ProcessStateConflictException.class);
        assertThatThrownBy(() -> operations().restart(saga.id(), AuthorizationContext.SYSTEM))
                .isInstanceOf(ProcessStateConflictException.class);
        context.getBean(RetryProcessUseCase.class).handle(new RetryProcessCommand(saga.id()));
        context.getBean(RestartProcessUseCase.class).handle(new RestartProcessCommand(saga.id()));
        runtime.advanceTime(Duration.ofMinutes(1));

        assertThat(saga).isCompensated();
        assertThat(runtime.invocationsOf("confirm")).hasSize(1);
        assertThat(runtime.invocationsOf("notify")).isEmpty();
        assertThat(runtime.invocationsOf("refund")).hasSize(1);
        assertThat(runtime.invocationsOf("release")).hasSize(1);
    }

    @Test
    void cancellingARollbackLeavesTheProcessCompensationFailed(WorkflowTestRuntime runtime) {
        var saga = aSagaThatFails(runtime, "rollback-cancel-1");
        assertThat(saga).isFailed().hasStepStatus("refund", StepExecutionStatus.PENDING);

        runtime.cancel(saga);

        // charge was never refunded and hold never released: not CANCELLED, which would say nothing of it
        assertThat(saga).isCompensationFailed().hasStepStatus("refund", StepExecutionStatus.CANCELLED);
        assertThat(runtime.invocationsOf("release")).isEmpty();

        runtime.cancel(saga);
        context.getBean(RetryProcessUseCase.class).handle(new RetryProcessCommand(saga.id()));
        runtime.advanceTime(Duration.ofMinutes(1));

        assertThat(saga).isCompensationFailed();
        assertThat(runtime.invocationsOf("confirm")).hasSize(1);
        assertThat(runtime.invocationsOf("release")).isEmpty();
    }

    @Test
    void aStepWhoseFailureItsGroupAlreadyHandledIsNotRetried(WorkflowTestRuntime runtime) {
        runtime.whenStep("hold").thenComplete();
        runtime.whenStep("confirm").thenFail("REJECTED", false).thenComplete();
        runtime.whenStep("release").thenComplete();
        var booking = runtime.start("saga-group-route", "group-handled-1", Map.of());
        assertThat(booking).isRunning().isWaitingAt("offer");

        var failed = booking.stepExecutions("confirm").getLast();
        assertThatThrownBy(() -> operations().retryStep(booking.id(), failed.id(), AuthorizationContext.SYSTEM))
                .isInstanceOf(ProcessStateConflictException.class);
        context.getBean(RetryStepExecutionUseCase.class).handle(new RetryStepExecutionCommand(failed.id()));
        runtime.runUntilIdle();

        runtime.completeTask(booking, "offer");

        // one end only: the route's. A revived confirm would have reached "reserved" as well.
        assertThat(booking).isCompleted().hasPassedSteps("offered").hasNotPassedSteps("reserved");
        assertThat(runtime.invocationsOf("confirm")).hasSize(1);
    }

    @Test
    void stepsSharingACompensationAreEachCompensated(WorkflowTestRuntime runtime) {
        runtime.whenStep("flight").thenComplete(Map.of("bookingId", "F-1"));
        runtime.whenStep("hotel").thenComplete(Map.of("bookingId", "H-1"));
        runtime.whenStep("pay").thenFail("DECLINED", false);
        runtime.whenStep("cancel-booking").thenComplete();

        var trip = runtime.start("saga-shared-compensation", "shared-1", Map.of());

        assertThat(trip).isCompensated();
        assertThat(runtime.invocationsOf("cancel-booking")).extracting(call -> call.variable("bookingId"))
                .containsExactly("H-1", "F-1");
    }

    @Test
    void aBusinessKeyIsNotHandedOnWhileItsHolderIsRollingBack(WorkflowTestRuntime runtime) {
        runtime.whenStep("hold").thenComplete();
        runtime.whenStep("pay").thenFail("DECLINED", false);
        var first = runtime.start("saga-key-reuse", "room-12", Map.of());
        assertThat(first).isFailed().hasStepStatus("release", StepExecutionStatus.PENDING);

        runtime.start("saga-key-reuse", "room-12", Map.of());

        // allowAfterFailed: the holder has not failed yet — it is still undoing its hold
        assertThat(runtime.processes("saga-key-reuse")).extracting(TestProcess::id).containsExactly(first.id());

        runtime.completeTask(first, "release");
        assertThat(first).isCompensated();
    }

    @Test
    void aFailedRunWhoseBusinessKeyALaterRunTookIsNotRevived(WorkflowTestRuntime runtime) {
        runtime.whenStep("pay").thenFail("DECLINED", false);
        var first = runtime.start("key-reuse-plain", "order-7", Map.of());
        assertThat(first).isFailed();
        var second = runtime.start("key-reuse-plain", "order-7", Map.of());
        assertThat(second.id()).isNotEqualTo(first.id());

        assertThatThrownBy(() -> operations().retry(first.id(), AuthorizationContext.SYSTEM))
                .isInstanceOf(ProcessStateConflictException.class).hasMessageContaining("business key");
        context.getBean(RetryProcessUseCase.class).handle(new RetryProcessCommand(first.id()));
        runtime.runUntilIdle();

        assertThat(runtime.processById(first.id())).isFailed();
        assertThat(runtime.invocationsOf("pay")).hasSize(2);
    }
}
