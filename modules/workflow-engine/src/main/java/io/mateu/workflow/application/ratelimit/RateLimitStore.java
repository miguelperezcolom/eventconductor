package io.mateu.workflow.application.ratelimit;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * The permits of each rate-limited topic (a fixed window) and the tasks waiting for one. Taking a permit is
 * atomic across pods; so is claiming a waiting task (only one pod dispatches it).
 */
public interface RateLimitStore {

    /** Takes one of {@code topic}'s permits for the window {@code now} falls in, if one is left. */
    boolean tryAcquire(String topic, int permits, Duration period, LocalDateTime now);

    /** When {@code topic}'s current window closes, if it has one. */
    Optional<LocalDateTime> windowEnd(String topic, Duration period);

    /** A task waiting for a permit. */
    record Deferred(String stepExecutionId, String processId, String topic, int priority, LocalDateTime deferredAt) {
    }

    void defer(Deferred task);

    /** Whether any task of {@code topic} is waiting. */
    boolean hasDeferred(String topic);

    /** The topics with waiting tasks. */
    List<String> deferredTopics();

    /**
     * The first {@code max} waiting tasks of {@code topic} in the order they are dispatched ({@link #fairOrder}):
     * higher priority first; within a priority one task per process in turn, each process's oldest first. The
     * order is over <em>all</em> the topic's waiting tasks, not over its oldest few: a process whose thousand
     * tasks were deferred first does not keep another process's single task out of the window.
     */
    List<Deferred> deferred(String topic, int max);

    /**
     * Claims a waiting task: true for exactly one caller, the one that may dispatch it. Called inside the
     * transaction that dispatches the task, when there is one, so that the claim is undone if the dispatch does
     * not commit (it failed, the pod died): the task then still waits.
     */
    boolean claim(String stepExecutionId);

    /**
     * The task claimed has been dispatched. For a store with no transaction around the claim and the dispatch,
     * whose claim only sets the task aside for a while: it forgets it now, and a task whose dispatcher died in
     * between waits again. Where the claim already removed it there is nothing to do.
     */
    default void dispatched(String stepExecutionId) {
    }

    /**
     * Priority first; within a priority, round-robin across processes (each process's oldest first), so every
     * process waiting at that priority gets a task out before any gets a second one. Processes take their turn
     * in the order of their oldest waiting task.
     */
    static List<Deferred> fairOrder(java.util.Collection<Deferred> tasks) {
        var byPriority = new java.util.TreeMap<Integer, java.util.LinkedHashMap<String, java.util.ArrayDeque<Deferred>>>(
                java.util.Comparator.reverseOrder());
        tasks.stream()
                .sorted(java.util.Comparator.comparing(Deferred::deferredAt).thenComparing(Deferred::stepExecutionId))
                .forEach(task -> byPriority.computeIfAbsent(task.priority(), p -> new java.util.LinkedHashMap<>())
                        .computeIfAbsent(task.processId(), p -> new java.util.ArrayDeque<>()).add(task));
        var ordered = new java.util.ArrayList<Deferred>(tasks.size());
        for (var processes : byPriority.values()) {
            boolean any = true;
            while (any) {
                any = false;
                for (var queue : processes.values()) {
                    var next = queue.poll();
                    if (next != null) {
                        ordered.add(next);
                        any = true;
                    }
                }
            }
        }
        return ordered;
    }

    long deferredCount();
}
