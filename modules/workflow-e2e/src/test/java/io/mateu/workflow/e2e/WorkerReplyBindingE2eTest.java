package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.StepsInjected;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A worker's reply answers the dispatch it was given, and no other: what comes in on {@code upstream} — from the
 * broker, or from the HTTP worker API — is held to the process and the attempt it names. The replies here are the
 * events a Kafka worker sends, taken by the very use case the consumer calls.
 */
class WorkerReplyBindingE2eTest extends AbstractE2eTest {

    private final List<TaskExecutionRequested> dispatched = new CopyOnWriteArrayList<>();

    /** Fails the first dispatch of the step and holds the second, which is what the step then waits for. */
    private TaskExecutionRequested retried(String businessKey) {
        worker.on("flaky", (request, callback, invocation) -> {
            dispatched.add(request);
            if (invocation == 1) {
                callback.fail("transient");
            }
        });
        createProcess("retry", businessKey);
        await().atMost(Duration.ofSeconds(10)).until(() -> dispatched.size() == 2);
        assertThat(dispatched.get(1).attempt()).isGreaterThan(dispatched.get(0).attempt());
        return dispatched.get(1);
    }

    private void arrives(io.mateu.workflow.ddd.DomainEvent event) {
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(event));
    }

    private static TaskStatusChanged completed(TaskExecutionRequested task, String processId, Integer attempt) {
        return new TaskStatusChanged(task.taskExecutionId(), TaskStatus.COMPLETED, List.of(new Variable("late", "yes")),
                processId, false, attempt);
    }

    private void stillWaits(String businessKey) {
        assertThat(step(businessKey, "flaky").getStatus())
                .isIn(StepExecutionStatus.PENDING, StepExecutionStatus.RUNNING);
        assertThat(process(businessKey).getVariables()).noneMatch(variable -> variable.name().equals("late"));
    }

    @Test
    void aReplyThatDoesNotSayItsAttemptDoesNotAnswerAStepThatWasDispatchedAgain() {
        var running = retried("unbound");

        arrives(completed(running, running.processId(), null));
        stillWaits("unbound");
        arrives(completed(running, running.processId(), dispatched.get(0).attempt()));
        stillWaits("unbound");

        arrives(completed(running, running.processId(), running.attempt()));
        assertThat(process("unbound").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
    }

    @Test
    void theSameReplyTwiceIsTakenOnce() {
        var running = retried("twice");
        var reply = completed(running, running.processId(), running.attempt());

        arrives(reply);
        arrives(reply);

        assertThat(process("twice").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(logsOf("twice").stream().filter(line -> line.contains("COMPLETED") && line.contains("Task")))
                .hasSizeLessThanOrEqualTo(1);
    }

    @Test
    void aReplyWithoutAnAttemptStillAnswersTheOnlyDispatchOfAStep() {
        worker.on("flaky", (request, callback, invocation) -> dispatched.add(request));
        createProcess("retry", "old-worker");

        arrives(completed(dispatched.get(0), null, null));

        assertThat(process("old-worker").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
    }

    @Test
    void aReplyThatNamesAnotherProcessIsNotTaken() {
        var running = retried("foreign");

        arrives(completed(running, "another-process", running.attempt()));

        stillWaits("foreign");
    }

    @Test
    void theInjectionOfAnAbandonedAttemptInjectsNothingAndDoesNotFailTheRunningOne() {
        worker.on("plan", (request, callback, invocation) -> {
            dispatched.add(request);
            if (invocation == 1) {
                callback.fail("transient");
            }
        });
        createProcess("dynamic-inject", "late-injection");
        retryProcessUseCase.handle(new io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand(
                process("late-injection").getId()));
        await().atMost(Duration.ofSeconds(10)).until(() -> dispatched.size() == 2);
        var task = dispatched.get(1);
        var steps = """
                [{"id":"task-a","type":"ACTION","name":"Task A","topic":"work","preconditionStepId":"plan"}]
                """;

        arrives(new StepsInjected(task.taskExecutionId(), task.processId(), steps, dispatched.get(0).attempt()));
        arrives(new StepsInjected(task.taskExecutionId(), "another-process", steps, task.attempt()));
        assertThat(steps("late-injection")).noneMatch(step -> "task-a".equals(step.getStepId()));
        assertThat(step("late-injection", "plan").getStatus()).isNotEqualTo(StepExecutionStatus.ERROR);

        arrives(new StepsInjected(task.taskExecutionId(), task.processId(), steps, task.attempt()));
        assertThat(steps("late-injection")).anyMatch(step -> "task-a".equals(step.getStepId()));
    }
}
