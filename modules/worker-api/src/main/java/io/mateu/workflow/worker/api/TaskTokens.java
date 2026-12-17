package io.mateu.workflow.worker.api;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;

import java.util.List;

/**
 * Where {@link TaskContext#tokenFor} gets its tokens: an access token for an audience, on behalf of the user a
 * task's process runs for (RFC 8693 token exchange). {@link DirectTaskTokens} exchanges the engine's initiator token
 * itself with this worker's client credentials; {@link EngineTaskTokens} asks the engine to, presenting the task's
 * assertion. Never persisted; cached in memory until shortly before the token expires.
 */
public interface TaskTokens {

    /**
     * @throws NoInitiatorException when the task's process does not run for a user
     */
    String tokenFor(TaskExecutionRequested task, String audience, List<String> scopes);

    /** No exchange configured: every call says so. */
    TaskTokens NONE = (task, audience, scopes) -> {
        throw new IllegalStateException("No token exchange is configured for this worker: set"
                + " eventconductor.worker.token-exchange.mode (direct or engine)");
    };

    /** Thrown when there is no user to act for: the process has no initiator, or it is the system or a service. */
    final class NoInitiatorException extends IllegalStateException {
        public NoInitiatorException(TaskExecutionRequested task) {
            super("Task " + task.taskExecutionId() + " runs for no user ("
                    + (task.initiator() == null ? "its process has no initiator" : "its initiator is "
                    + task.initiator().type() + " " + task.initiator().subject())
                    + "): there is nobody to get a token on behalf of");
        }
    }

    /** Fails unless the task runs for a user. */
    static void requireUser(TaskExecutionRequested task) {
        if (task.initiator() == null || !task.initiator().isUser()) throw new NoInitiatorException(task);
    }
}
