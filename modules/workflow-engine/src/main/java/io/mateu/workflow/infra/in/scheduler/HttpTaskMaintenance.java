package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.application.httpworkers.HttpTask;
import io.mateu.workflow.application.httpworkers.HttpTaskQueue;
import io.mateu.workflow.application.httpworkers.HttpTaskService;
import io.mateu.workflow.application.httpworkers.HttpTaskSignal;
import io.mateu.workflow.application.httpworkers.HttpWorkerMetrics;
import io.mateu.workflow.time.EngineClock;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.function.Predicate;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The HTTP worker queue's periodic pass: purges cancelled tasks whose lease expired (their worker
 * never came back to hear it) and orphans older than {@code orphan-retention}, refreshes the
 * {@code eventconductor.workers.http.queued} gauges, and wakes the long-poll dispatcher so tasks whose
 * lease expired are offered to waiting workers at once rather than at their next poll.
 *
 * <p>An orphan is a task whose step moved on without its cancellation reaching the queue: the step
 * execution is finished, or gone with its process. Age only makes a task a <em>candidate</em> — a step
 * may wait a week for a worker, or a worker may hold a task that long, heartbeating — so each old task's
 * step is looked up, and only the dispatch that was looked at is removed. A pass looks at one batch,
 * and the next one carries on where it stopped, so old tasks that are still owed never hide orphans
 * behind them. With nothing to tell an orphan by, no task is removed for its age.
 *
 * <p>Expiry itself needs no pass — an expired lease simply matches the next claim — so a missed or
 * late pass delays a purge, never a redelivery.
 *
 * <p>Time: the orphan cut-off is a retention cut-off, business time, so it is read from
 * {@link EngineClock} (as {@code created_at} is written); lease expiry is compared on the lease clock
 * ({@link HttpTaskService#now()}), wall time — see {@code HttpTaskService}. Every node may run it: the
 * deletes are idempotent.
 */
@Slf4j
public class HttpTaskMaintenance implements SchedulerPass {

    /** How many old tasks one pass looks up. */
    static final int ORPHAN_BATCH = 200;

    private final HttpTaskQueue queue;
    private final HttpTaskService service;
    private final HttpTaskSignal signal;
    private final HttpWorkerMetrics metrics;
    private final Duration interval;
    private final Duration orphanRetention;
    private final boolean background;
    private final Predicate<HttpTask> orphan;
    /** Where the walk over old tasks stopped; null starts over. Per node: every node walks on its own. */
    private String orphanCursor;
    private ScheduledExecutorService scheduler;

    /** A pass that removes no task for its age: it has nothing to tell an orphan from a task still owed. */
    public HttpTaskMaintenance(HttpTaskQueue queue, HttpTaskService service, HttpTaskSignal signal,
                               HttpWorkerMetrics metrics, Duration interval, Duration orphanRetention,
                               boolean background) {
        this(queue, service, signal, metrics, interval, orphanRetention, background, null);
    }

    /**
     * @param orphan whether a task queued longer than {@code orphanRetention} is owed to nobody any more
     *               (its step execution finished or is gone); null: no task is removed for its age
     */
    public HttpTaskMaintenance(HttpTaskQueue queue, HttpTaskService service, HttpTaskSignal signal,
                               HttpWorkerMetrics metrics, Duration interval, Duration orphanRetention,
                               boolean background, Predicate<HttpTask> orphan) {
        this.orphan = orphan;
        this.queue = queue;
        this.service = service;
        this.signal = signal;
        this.metrics = metrics;
        this.interval = interval;
        this.orphanRetention = orphanRetention;
        this.background = background;
    }

    public void start() {
        if (!background) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "http-workers-maintenance");
            thread.setDaemon(true);
            return thread;
        });
        var millis = Math.max(10, interval.toMillis());
        scheduler.scheduleWithFixedDelay(this::runQuietly, 0, millis, TimeUnit.MILLISECONDS);
    }

    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** One pass: purge, refresh the gauges, wake the waiters. */
    @Override
    public int runOnce() {
        var purged = queue.purge(service.now()) + purgeOrphans();
        if (purged > 0) {
            log.info("Purged {} cancelled or orphaned HTTP worker task(s)", purged);
        }
        var counts = queue.counts(service.now());
        metrics.queueCounts(counts.available(), counts.leased());
        if (counts.available() > 0) {
            signal.raise();
        }
        return purged;
    }

    /** Looks at the next batch of old tasks and removes those whose step no longer waits for them. */
    private synchronized int purgeOrphans() {
        if (orphan == null) {
            return 0;
        }
        var old = queue.queuedBefore(EngineClock.now().minus(orphanRetention), orphanCursor, ORPHAN_BATCH);
        int removed = 0;
        for (var task : old) {
            // Its attempt, not just its id: a dispatch queued since this one was read is not the one judged.
            if (orphan.test(task) && queue.remove(task.id(), task.attempt())) {
                removed++;
            }
        }
        orphanCursor = old.size() < ORPHAN_BATCH ? null : old.get(old.size() - 1).id();
        return removed;
    }

    void runQuietly() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("HTTP worker queue maintenance failed, will try again: {}", e.toString());
        }
    }
}
