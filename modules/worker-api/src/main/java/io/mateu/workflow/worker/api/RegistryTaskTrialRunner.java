package io.mateu.workflow.worker.api;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.trial.TaskTrialOutcome;
import io.mateu.workflow.trial.TaskTrialRunner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Trial runs ("try a step") of the tasks this service's {@link TaskRegistry} serves: each through a
 * {@link TaskDispatcher} of its own — the same binding, the same handler, the same outcome mapping as a
 * dispatched task — whose reply sink keeps the answer instead of sending it to the engine. No cancellation,
 * no variable encryption (the variables are the developer's sample, in clear), no tracing.
 */
public final class RegistryTaskTrialRunner implements TaskTrialRunner {

    private final TaskRegistry registry;

    public RegistryTaskTrialRunner(TaskRegistry registry) {
        this.registry = registry;
    }

    @Override
    public boolean serves(String taskId) {
        return taskId != null && !taskId.isBlank() && registry.lookup(taskId) != null;
    }

    @Override
    public TaskTrialOutcome run(TaskExecutionRequested task) {
        var sink = new KeepingSink();
        new TaskDispatcher(registry, sink, Cancellations.NONE, true, TaskTracing.NOOP).dispatch(task);
        if (sink.outcome == null) {
            return TaskTrialOutcome.failed("The task ended without an answer.", List.of(), sink.observed);
        }
        return sink.outcome;
    }

    /** Keeps the one answer of the run, and what the handler observed on the way. */
    private static final class KeepingSink implements TaskReplySink {
        final Map<String, Object> observed = new LinkedHashMap<>();
        TaskTrialOutcome outcome;

        @Override
        public void running(TaskExecutionRequested task) {
        }

        @Override
        public void completed(TaskExecutionRequested task, List<Variable> variables) {
            outcome = TaskTrialOutcome.completed(variables, observed);
        }

        @Override
        public void failed(TaskExecutionRequested task, List<Variable> variables, String reason) {
            outcome = TaskTrialOutcome.failed(reason, variables, observed);
        }

        @Override
        public void observed(TaskExecutionRequested task, String what, Object value) {
            if (what != null) {
                observed.put(what, value);
            }
        }
    }
}
