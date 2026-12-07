package io.mateu.workflow.application.detached;

/**
 * Tasks the engine hands to a worker that belong to no process: a polling trigger's {@code http-poll@1}, for
 * one. They travel exactly like a step's task — the same {@code TaskExecutionRequested}, topics, workers and
 * replies — and are told apart by their task execution id, {@code detached:<owner>:<key>}: a reply whose id
 * has that prefix is not a step's, and goes to the {@link DetachedTaskHandler} of that owner instead of to a
 * step execution. A generic primitive: the engine knows nothing of what the owner does with the reply.
 */
public final class DetachedTasks {

    /** The prefix of every detached task's execution id. */
    public static final String PREFIX = "detached:";

    private DetachedTasks() {
    }

    /**
     * A detached task execution id.
     *
     * @param owner the {@link DetachedTaskHandler#owner()} its replies go to; letters, digits and '-'
     * @param key   what the owner needs to recognise the reply (it may hold ':')
     */
    public static String id(String owner, String key) {
        if (owner == null || !owner.matches("[A-Za-z0-9-]+")) {
            throw new IllegalArgumentException("A detached task owner is letters, digits and '-': " + owner);
        }
        return PREFIX + owner + ":" + (key == null ? "" : key);
    }

    /** Whether a task execution id is a detached task's. */
    public static boolean isDetached(String taskExecutionId) {
        return taskExecutionId != null && taskExecutionId.startsWith(PREFIX);
    }

    /** The owner of a detached task execution id; null when it is not one. */
    public static String ownerOf(String taskExecutionId) {
        if (!isDetached(taskExecutionId)) {
            return null;
        }
        var rest = taskExecutionId.substring(PREFIX.length());
        var colon = rest.indexOf(':');
        return colon < 0 ? rest : rest.substring(0, colon);
    }

    /** The key of a detached task execution id (what follows its owner); null when it is not one. */
    public static String keyOf(String taskExecutionId) {
        if (!isDetached(taskExecutionId)) {
            return null;
        }
        var rest = taskExecutionId.substring(PREFIX.length());
        var colon = rest.indexOf(':');
        return colon < 0 ? "" : rest.substring(colon + 1);
    }
}
