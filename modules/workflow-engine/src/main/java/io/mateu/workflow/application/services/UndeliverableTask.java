package io.mateu.workflow.application.services;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.kafka.PermanentSendFailures;
import io.mateu.workflow.ddd.DomainEvent;

import java.util.List;

/**
 * What the engine tells itself when a task can never reach a worker: the broker refuses the record for its size
 * or for the topic it names. The step fails, finally and with the reason, instead of staying PENDING for good.
 */
public final class UndeliverableTask {

    /** Opens the reason in the process's log. */
    public static final String CODE = "TASK_NOT_DELIVERABLE";

    private UndeliverableTask() {
    }

    /** The same for a child process whose request can never be delivered: the step that waits for it fails. */
    public static List<DomainEvent> childFailure(io.mateu.workflow.domain.aggregates.StepExecution parent, Throwable cause) {
        var reason = CODE + ": the request to start the child process could not be sent, and sending it again would not"
                + " help — " + PermanentSendFailures.reason(cause);
        return List.of(
                new TaskLogEmitted(parent.id(), io.mateu.workflow.dtos.MessageType.Error, reason),
                new TaskStatusChanged(parent.id(), TaskStatus.ERROR, List.of(), parent.getProcessId(), true,
                        parent.getDispatchCount(), parent.getInvocationId(), false, null));
    }

    /** The log line and the failure, in the order they are to be published. */
    public static List<DomainEvent> failure(TaskExecutionRequested task, Throwable cause) {
        var reason = CODE + ": the task could not be sent to its worker, and sending it again would not help — "
                + PermanentSendFailures.reason(cause);
        return List.of(
                new TaskLogEmitted(task.taskExecutionId(), io.mateu.workflow.dtos.MessageType.Error, reason),
                new TaskStatusChanged(task.taskExecutionId(), TaskStatus.ERROR, List.of(), task.processId(), true,
                        task.attempt(), task.invocationId(), false, null));
    }
}
