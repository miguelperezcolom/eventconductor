package io.mateu.workflow.application.detached;

import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;

import java.util.List;

/**
 * A worker's report on a detached task.
 *
 * @param taskExecutionId the detached id ({@link DetachedTasks})
 * @param status          RUNNING, COMPLETED or ERROR
 * @param variables       the task's output (COMPLETED) or what it reported with a failure
 * @param reason          why it failed, when the transport carries it with the reply (embedded mode); in kafka
 *                        mode it arrives separately, through {@link DetachedTaskHandler#onLog}
 * @param nonRetryable    the worker declared the failure final
 */
public record DetachedTaskReply(String taskExecutionId, StepExecutionStatus status, List<Variable> variables,
                                String reason, boolean nonRetryable) {

    public DetachedTaskReply {
        variables = variables == null ? List.of() : List.copyOf(variables);
    }

    /** The key the owner gave the task ({@link DetachedTasks#keyOf}). */
    public String key() {
        return DetachedTasks.keyOf(taskExecutionId);
    }

    /** A variable's value, or null. */
    public String variable(String name) {
        return variables.stream().filter(v -> name.equals(v.name())).map(Variable::value).findFirst().orElse(null);
    }
}
