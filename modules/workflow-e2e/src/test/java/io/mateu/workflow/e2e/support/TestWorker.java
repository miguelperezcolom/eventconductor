package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.EmbeddedTaskExecutor;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Programmable embedded worker used by the e2e tests. It is the single
 * {@link EmbeddedTaskExecutor} the engine dispatches every task to; tests register a
 * {@link Behavior} per step id and inspect how many times each step was invoked.
 *
 * <p>In embedded + memory mode task execution is synchronous and reentrant: completing a
 * step here drives the engine forward on the same thread, so most scenarios run to
 * completion within a single {@code createProcess} call. Behaviors that do NOT respond
 * (see {@link #deferForever()}) leave the step in flight so timeout/cancellation paths can
 * be exercised.
 */
public class TestWorker implements EmbeddedTaskExecutor {

    /** What the worker does when it receives a task for a given step. */
    public interface Behavior {
        void run(TaskExecutionRequested request, WorkerCallback callback, int invocation);
    }

    /** Callback the worker uses to report back to the engine. */
    public interface WorkerCallback {
        void complete(List<Variable> variables);
        void complete();
        void fail();
        /** Fail with a reason — e.g. one marked final with {@code FailureMarkers.NON_RETRYABLE}. */
        void fail(String reason);
        /** Fail reporting variables with the failure — e.g. the {@code __usage} a failed model call still spent. */
        default void fail(List<Variable> variables, String reason) {
            fail(reason);
        }
    }

    private final UpdateStepExecutionUseCase updateStepExecution;
    private final Map<String, Behavior> behaviors = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> invocations = new ConcurrentHashMap<>();
    private final List<TaskExecutionRequested> received = new CopyOnWriteArrayList<>();

    /** Serves the built-in publish-event task of a step no test programmed: the real handler, as the platform ships it. */
    private final io.mateu.workflow.worker.events.PublishEventHandler publishEvent;

    public TestWorker(UpdateStepExecutionUseCase updateStepExecution) {
        this(updateStepExecution, null);
    }

    public TestWorker(UpdateStepExecutionUseCase updateStepExecution,
                      io.mateu.workflow.worker.events.EventSink eventSink) {
        this.updateStepExecution = updateStepExecution;
        this.publishEvent = eventSink == null ? null : new io.mateu.workflow.worker.events.PublishEventHandler(eventSink);
    }

    public void on(String stepId, Behavior behavior) {
        behaviors.put(stepId, behavior);
    }

    private volatile java.util.Queue<Runnable> answers;

    /** Leaves every answer in {@code queue} for the test to give, as a worker in another process does; null answers inline. */
    public void answerThrough(java.util.Queue<Runnable> queue) {
        answers = queue;
    }

    /** Resets registered behaviors and recorded invocations between tests. */
    public void clear() {
        behaviors.clear();
        invocations.clear();
        received.clear();
        answers = null;
    }

    /** Domain variable a worker writes back onto the process. */
    public static Variable var(String name, String value) {
        return new Variable(name, value);
    }

    /** Behavior: succeed immediately, writing the given variables onto the process. */
    public static Behavior succeed(Variable... variables) {
        return (req, cb, invocation) -> cb.complete(List.of(variables));
    }

    /** Behavior: report ERROR every time (drives retries / failure). */
    public static Behavior fail() {
        return (req, cb, invocation) -> cb.fail();
    }

    /** Behavior: report ERROR with this reason every time. */
    public static Behavior failWith(String reason) {
        return (req, cb, invocation) -> cb.fail(reason);
    }

    /** Behavior: fail the first {@code failures} invocations, then succeed. */
    public static Behavior failThenSucceed(int failures) {
        return (req, cb, invocation) -> {
            if (invocation <= failures) {
                cb.fail();
            } else {
                cb.complete();
            }
        };
    }

    /** Behavior: never respond — leaves the step PENDING/RUNNING (for timeout/cancel tests). */
    public static Behavior deferForever() {
        return (req, cb, invocation) -> { /* no callback */ };
    }

    /** Behavior: the built-in publish-event task — sends the step's rendered event, then completes. */
    private Behavior publishing() {
        return (req, cb, invocation) -> {
            var event = req.variables().stream().filter(variable -> "__event".equals(variable.name()))
                    .map(io.mateu.workflow.dtos.Variable::value).findFirst().orElse(null);
            try {
                publishEvent.handle(new io.mateu.workflow.worker.events.PublishEventHandler.Input(
                        event == null ? null : com.fasterxml.jackson.databind.node.TextNode.valueOf(event)), null);
            } catch (Exception e) {
                cb.fail(e.getMessage());
                return;
            }
            cb.complete();
        };
    }

    public int invocationsOf(String stepId) {
        var counter = invocations.get(stepId);
        return counter == null ? 0 : counter.get();
    }

    public List<TaskExecutionRequested> received() {
        return List.copyOf(received);
    }

    @Override
    public void execute(TaskExecutionRequested request) {
        received.add(request);
        int invocation = invocations.computeIfAbsent(request.stepId(), k -> new AtomicInteger()).incrementAndGet();
        var behavior = behaviors.getOrDefault(request.stepId(),
                publishEvent != null && request.taskId() != null && request.taskId().startsWith("publish-event@")
                        ? publishing() : succeed());
        var queue = answers;
        if (queue != null) {
            queue.add(() -> behavior.run(request, callbackFor(request), invocation));
            return;
        }
        behavior.run(request, callbackFor(request), invocation);
    }

    /** Echoes the task's attempt (and an AGENT task's invocation), as a worker replying through {@code WorkerReply} does. */
    private WorkerCallback callbackFor(TaskExecutionRequested request) {
        return new WorkerCallback() {
            /** An answer given while the engine moves the process is given again, as the engine does with a real one. */
            private void report(UpdateStepExecutionCommand answer) {
                for (int attempt = 1; ; attempt++) {
                    try {
                        updateStepExecution.handle(answer);
                        return;
                    } catch (RuntimeException e) {
                        if (attempt == 5 || !io.mateu.workflow.application.services.EventFailures.lostARace(e)
                                || org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
                            throw e;
                        }
                        java.util.concurrent.locks.LockSupport.parkNanos(20_000_000L * attempt);
                    }
                }
            }

            @Override
            public void complete(List<Variable> variables) {
                report(new UpdateStepExecutionCommand(
                        request.taskExecutionId(), variables, "", StepExecutionStatus.COMPLETED, false, request.attempt(),
                        request.invocationId(), false, null));
            }

            @Override
            public void complete() {
                complete(List.of());
            }

            @Override
            public void fail() {
                fail("boom");
            }

            @Override
            public void fail(String reason) {
                fail(List.of(), reason);
            }

            @Override
            public void fail(List<Variable> variables, String reason) {
                report(new UpdateStepExecutionCommand(
                        request.taskExecutionId(), variables, reason, StepExecutionStatus.ERROR, false, request.attempt(),
                        request.invocationId(), false, null));
            }
        };
    }
}
