package io.mateu.workflow.application.detached;

import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Routes the replies of detached tasks ({@link DetachedTasks}) to their owner's {@link DetachedTaskHandler}.
 * Called where every reply enters the engine — the step-execution update and the task log — before anything
 * looks the id up as a step execution. A reply whose owner has no handler here is dropped with a warning: the
 * module that dispatched it is not on this node's classpath, and there is no step to fail.
 */
@Service
@Slf4j
public class DetachedTaskReplies {

    private final ObjectProvider<DetachedTaskHandler> handlers;

    public DetachedTaskReplies(ObjectProvider<DetachedTaskHandler> handlers) {
        this.handlers = handlers;
    }

    /** Hands a status report to its owner. */
    public void route(UpdateStepExecutionCommand command) {
        var handler = handlerOf(command.stepId());
        if (handler != null) {
            handler.onReply(new DetachedTaskReply(command.stepId(), command.status(), command.variables(),
                    command.log() == null || command.log().isBlank() ? null : command.log(), command.nonRetryable()));
        }
    }

    /** Hands a log line to its owner. */
    public void routeLog(String taskExecutionId, io.mateu.workflow.dtos.MessageType type, String message) {
        var handler = handlerOf(taskExecutionId);
        if (handler != null) {
            handler.onLog(taskExecutionId, type, message);
        }
    }

    private DetachedTaskHandler handlerOf(String taskExecutionId) {
        var owner = DetachedTasks.ownerOf(taskExecutionId);
        var handler = handlers.orderedStream().filter(h -> h.owner().equals(owner)).findFirst().orElse(null);
        if (handler == null) {
            log.warn("A reply for detached task {} arrived, but nothing on this node handles '{}' tasks: dropped",
                    taskExecutionId, owner);
        }
        return handler;
    }
}
