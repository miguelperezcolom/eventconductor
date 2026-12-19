package io.mateu.workflow.test;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.ProcessOperationsService.ProcessStateConflictException;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A PROCESS step and the children it runs: one child answers for the step at a time. */
@EventConductorTest
class ChildProcessLifecycleTest {

    @Autowired ApplicationContext context;

    @Test
    void aFailedChildIsNotReplacedUntilItsRollbackEnds(WorkflowTestRuntime runtime) {
        runtime.whenStep("reserve").thenComplete();
        runtime.whenStep("work").thenFail("BROKEN", false).thenComplete();
        runtime.whenStep("after").thenComplete();
        var parent = runtime.start("parent-of-saga", "child-rollback-1", Map.of());
        var first = childrenOf(runtime, parent).getFirst();
        assertThat(first).isFailed().hasStepStatus("unreserve", StepExecutionStatus.PENDING);

        runtime.advanceTime(Duration.ofMinutes(1));

        // the step's retry would start the next child beside one that is still undoing its work
        assertThat(parent).isRunning().hasStepStatus("kid", StepExecutionStatus.PENDING);
        assertThat(childrenOf(runtime, parent)).hasSize(1);

        runtime.completeTask(first, "unreserve");
        runtime.advanceTime(Duration.ofMinutes(1));

        assertThat(first).isCompensated();
        assertThat(childrenOf(runtime, parent)).hasSize(2);
        assertThat(parent).isCompleted();
        assertThat(runtime.invocationsOf("unreserve")).hasSize(1);
    }

    @Test
    void aChildCompletingWhileItsStepWaitsToRetryCompletesTheStep(WorkflowTestRuntime runtime) {
        runtime.whenStep("reserve").thenComplete();
        runtime.whenStep("after").thenComplete();
        var parent = runtime.start("parent-of-saga", "child-backoff-1", Map.of());
        var child = childrenOf(runtime, parent).getFirst();
        assertThat(child).isWaitingAt("work");

        // the step times out with a retry left and waits out its backoff; the child is still running
        runtime.clock().advanceTo(runtime.clock().instant().plus(Duration.ofMinutes(10).plusMillis(2)));
        runtime.runUntilIdle();
        assertThat(parent).hasStepStatus("kid", StepExecutionStatus.AWAITING_RETRY);

        runtime.completeTask(child, "work");
        runtime.advanceTime(Duration.ofMinutes(30));

        assertThat(child).isCompleted();
        assertThat(parent).isCompleted();
        assertThat(childrenOf(runtime, parent)).hasSize(1);
    }

    @Test
    void aChildItsStepHasReplacedIsNotRevived(WorkflowTestRuntime runtime) {
        runtime.whenStep("reserve").thenFail("BROKEN", false).thenComplete();
        runtime.whenStep("after").thenComplete();
        var parent = runtime.start("parent-of-saga", "child-replaced-1", Map.of());
        runtime.advanceTime(Duration.ofMinutes(1));
        var children = childrenOf(runtime, parent);
        assertThat(children).hasSize(2);
        var first = children.stream().filter(child -> !child.businessKey().contains("#")).findFirst().orElseThrow();
        var second = children.stream().filter(child -> child.businessKey().endsWith("#2")).findFirst().orElseThrow();
        assertThat(first).isFailed();
        assertThat(second).isWaitingAt("work");

        assertThatThrownBy(() -> context.getBean(ProcessOperationsService.class)
                .retry(first.id(), AuthorizationContext.SYSTEM))
                .isInstanceOf(ProcessStateConflictException.class).hasMessageContaining("another child process");
        context.getBean(RetryProcessUseCase.class).handle(new RetryProcessCommand(first.id()));
        runtime.runUntilIdle();
        assertThat(first).isFailed();

        runtime.completeTask(second, "work");

        assertThat(parent).isCompleted();
        assertThat(runtime.invocationsOf("reserve")).hasSize(2);
    }

    @Test
    void aChildWorkflowThatAcceptsNoInstancesFailsTheStep(WorkflowTestRuntime runtime) {
        var parent = runtime.start("parent-of-retired", "child-retired-1", Map.of());
        runtime.advanceTime(Duration.ofMinutes(1));

        // not retried: a disabled definition refuses the next attempt as well
        assertThat(parent).isFailed().hasStepStatus("kid", StepExecutionStatus.ERROR);
        assertThat(parent).stepExecutions("kid").hasSize(1);
        assertThat(runtime.processes("child-retired")).isEmpty();
    }

    /** The children the parent's PROCESS step started. */
    private static List<TestProcess> childrenOf(WorkflowTestRuntime runtime, TestProcess parent) {
        var key = "parent:" + parent.stepExecutions("kid").getFirst().id();
        return runtime.processes("child-saga").stream()
                .filter(child -> child.businessKey().equals(key) || child.businessKey().startsWith(key + "#"))
                .toList();
    }
}
