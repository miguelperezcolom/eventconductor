package io.mateu.workflow.application.detached;

/**
 * Receives the replies of the detached tasks of one owner ({@link DetachedTasks}). A bean of a module that
 * dispatches tasks outside any process — the engine routes to it and does nothing else with the reply.
 *
 * <p>A reply may arrive on any node of the cluster (it is not keyed by a process), more than once (a
 * redelivery) and late (after the owner gave up on it): an implementation keeps what it needs in shared
 * storage and recognises a reply by its key.
 */
public interface DetachedTaskHandler {

    /** The owner segment of the task execution ids this handles ({@code detached:<owner>:…}). */
    String owner();

    /** A worker reported on a detached task: RUNNING, COMPLETED or ERROR (with its variables). */
    void onReply(DetachedTaskReply reply);

    /**
     * A worker logged a line against a detached task — in kafka mode the reason of a failure travels this way,
     * separately from the ERROR reply, and possibly to another node. Ignored by default.
     */
    default void onLog(String taskExecutionId, io.mateu.workflow.dtos.MessageType type, String message) {
    }
}
