package io.mateu.workflow.worker.api;

/**
 * The runtime's view of cancellations, abstracted from how they arrive. The Kafka adapter backs it
 * with {@code CancelledTasks} (cancellations ride the inbound topic); the embedded adapter — which
 * the engine never sends cancellations to — backs it with a no-op that is never cancelled.
 */
public interface Cancellations {

    /**
     * Whether this task was cancelled, <b>consuming</b> the record so it fires once. The dispatcher
     * calls it before starting and before replying.
     */
    boolean claim(String taskExecutionId);

    /** Whether this task is cancelled, <b>without</b> consuming — for {@code TaskContext.isCancelled()}. */
    boolean isCancelled(String taskExecutionId);

    /**
     * {@link #claim(String)} for one attempt of the task: a cancellation of an earlier attempt (one that
     * timed out, now retried) does not cancel this one. Defaults to ignoring the attempt.
     */
    default boolean claim(String taskExecutionId, Integer attempt) {
        return claim(taskExecutionId);
    }

    /** {@link #isCancelled(String)} for one attempt of the task. Defaults to ignoring the attempt. */
    default boolean isCancelled(String taskExecutionId, Integer attempt) {
        return isCancelled(taskExecutionId);
    }

    /** A no-op that is never cancelled — the embedded adapter's default. */
    Cancellations NONE = new Cancellations() {
        public boolean claim(String taskExecutionId) {
            return false;
        }

        public boolean isCancelled(String taskExecutionId) {
            return false;
        }
    };
}
