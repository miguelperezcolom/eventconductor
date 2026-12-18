package io.mateu.workflow.worker;

import io.mateu.workflow.dtos.events.integration.TaskCancellationRequested;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The other half of {@link WorkerReply}: what a worker does when the engine tells it to stop.
 *
 * <p>The engine publishes {@link TaskCancellationRequested} on the same {@code downstream}
 * destination the task itself arrived on — when a step times out, when an operator cancels the
 * process, and (since the same hole was found in both) when a saga rollback or an END transition
 * gives up on a step a worker is still running. Every worker in this repository filtered those
 * events out, so cancellation was a contract the engine kept and nobody listened to: the worker
 * went on and booked the reservation for a saga that had already been rolled back.
 *
 * <p>Two things are needed to honour it, and a worker that only does the obvious one is still
 * broken:
 *
 * <ul>
 *   <li><b>Stop the work that is running.</b> {@link #when(String)} is a signal to hang the work
 *       off, so it is abandoned rather than merely unreported.</li>
 *   <li><b>Remember cancellations that arrive first.</b> The cancellation and the task travel on
 *       different partitions, so the order between them is not guaranteed; a worker that only
 *       listens while working misses the ones that overtake the task. {@link #claim(String)} is
 *       the check to make before starting.</li>
 * </ul>
 *
 * <p>None of this makes cancellation reliable, and it is not meant to: it races with the work, so
 * the reservation may already exist when the event lands. Idempotency in the worker is what makes
 * that survivable — cancellation only narrows the window.
 *
 * <p>The set of remembered ids is bounded: a worker that never sees the tasks for the
 * cancellations it receives would otherwise grow one entry per cancellation, forever.
 */
public final class CancelledTasks {

    /** How many not-yet-matched cancellations to keep. Oldest is dropped first. */
    static final int REMEMBERED = 10_000;

    /** A cancellation that applies to every attempt (one from an engine that sends none). */
    private static final int EVERY_ATTEMPT = Integer.MAX_VALUE;

    /**
     * Task execution id → the highest attempt cancelled. A retry dispatches the same step execution
     * again, so the id alone cannot tell the attempt that timed out from the retry that followed it:
     * remembered by id, the cancellation of the first swallowed the second, and the retry was never
     * started. The step then waited out its timeout again, which spent another retry.
     */
    private final Map<String, Integer> cancelled = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > REMEMBERED;
                }
            });

    private record Signal(String taskExecutionId, int upToAttempt) {
    }

    private final Sinks.Many<Signal> live = Sinks.many().multicast().directBestEffort();

    /** Records a cancellation received from the engine. */
    public void accept(TaskCancellationRequested event) {
        cancel(event.taskId(), event.attempt());
    }

    /**
     * Records a cancellation of every attempt of a task execution. The id is the engine's step execution id: it
     * travels as {@code taskId} on the cancellation and as {@code taskExecutionId} on the task,
     * which are the same value under two names.
     */
    public void cancel(String taskExecutionId) {
        cancel(taskExecutionId, null);
    }

    /** Records a cancellation of attempts up to {@code attempt} of a task execution ({@code null}: all of them). */
    public void cancel(String taskExecutionId, Integer attempt) {
        int upTo = attempt == null ? EVERY_ATTEMPT : attempt;
        cancelled.merge(taskExecutionId, upTo, Math::max);
        // Best effort by design: with no worker currently on this task there is nobody to wake,
        // and the map above is what makes the cancellation survive until the task shows up.
        live.tryEmitNext(new Signal(taskExecutionId, upTo));
    }

    /**
     * Whether this task was cancelled, consuming the record so it cannot fire twice. Call it
     * before starting a task and again before reporting it done.
     */
    public boolean claim(String taskExecutionId) {
        return claim(taskExecutionId, null);
    }

    /**
     * Whether this attempt of the task was cancelled, consuming the record. A cancellation of an earlier
     * attempt is consumed too, and does not cancel this one: it was meant for a dispatch that is over.
     */
    public boolean claim(String taskExecutionId, Integer attempt) {
        var upTo = cancelled.remove(taskExecutionId);
        return upTo != null && covers(upTo, attempt);
    }

    /**
     * Whether this task is currently recorded as cancelled, <b>without</b> consuming the record.
     * For a running handler to poll mid-flight (the imperative worker runtime's {@code
     * TaskContext.isCancelled()}); the before-start and before-reply checks stay {@link #claim} so
     * a single cancellation still fires exactly once.
     */
    public boolean isCancelled(String taskExecutionId) {
        return isCancelled(taskExecutionId, null);
    }

    /** {@link #isCancelled(String)} for one attempt of the task. */
    public boolean isCancelled(String taskExecutionId, Integer attempt) {
        var upTo = cancelled.get(taskExecutionId);
        return upTo != null && covers(upTo, attempt);
    }

    /**
     * Completes when this task is cancelled. Never completes otherwise, which is what makes it
     * usable as the "other" of a {@code takeUntilOther}: it only ever cuts work short on purpose.
     */
    public Mono<String> when(String taskExecutionId) {
        return when(taskExecutionId, null);
    }

    /** {@link #when(String)} for one attempt of the task: a cancellation of an earlier one does not cut it short. */
    public Mono<String> when(String taskExecutionId, Integer attempt) {
        return live.asFlux()
                .filter(signal -> signal.taskExecutionId().equals(taskExecutionId) && covers(signal.upToAttempt(), attempt))
                .map(Signal::taskExecutionId)
                .next();
    }

    private static boolean covers(int upToAttempt, Integer attempt) {
        return attempt == null || attempt <= upToAttempt;
    }
}
