package io.mateu.workflow.application.httpworkers;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Task streams (2.50): a worker holds one connection open — Server-Sent Events in the REST layer — and
 * is pushed the tasks leased to it, instead of long-polling. Replies keep using the ordinary worker
 * endpoints.
 *
 * <p><b>No queue logic of its own.</b> A stream with room asks {@link HttpTaskWaiters#activate} for
 * exactly that many tasks, as a long-poll would, and pushes what it gets: the same claim, lease, attempt,
 * lease token, delivery count and RUNNING report, the same fairness and wake-ups, and — while it waits —
 * one of the node's {@code max-waiting} slots. A stream that cannot get one (429) tries again after the
 * poll interval.
 *
 * <p><b>Flow control.</b> A stream never holds more than {@code maxTasks} tasks leased and unanswered. A
 * task stops counting when it is answered on this node ({@link HttpTaskService#onAnswered}: complete,
 * fail, a heard cancellation — the slot is freed at once) or, checked against the queue every
 * {@code verify-interval} while the stream is full, when its row is gone (answered on another node), its
 * lease was taken by someone else or has expired.
 *
 * <p><b>Disconnects.</b> A stream ends when its outlet fails (the client went away; found out at the latest
 * on the next keepalive), the REST layer closes it (timeout, error) or the node stops. Its pending activation
 * is withdrawn — tasks the dispatcher handed it in that instant are given back — and the tasks already pushed
 * keep their leases: answered by the worker, or redelivered when the lease expires (at-least-once).
 *
 * <p><b>Threads.</b> One virtual thread per stream, which alone writes to its outlet; at most
 * {@code max-streams} streams per node.
 */
@Slf4j
public class HttpTaskStreams {

    /** Where a stream's events go: the SSE connection. Called from the stream's own thread only. */
    public interface Outlet {
        /** Pushes a leased task; throws when the client is gone. */
        void task(HttpTask task) throws IOException;

        /** A keepalive; throws when the client is gone. */
        void ping() throws IOException;

        /** The stream is over: end the response, quietly if it is already gone. */
        void close();
    }

    /**
     * @param keepalive      how often an idle stream sends a ping
     * @param maxStreams     how many streams may be open on this node at once
     * @param activationWait how long one activation of a stream waits for tasks before it is renewed
     * @param verifyInterval how often a full stream checks its tasks against the queue
     * @param retryDelay     the pause after an activation was refused (the node's max-waiting was reached)
     */
    public record Settings(Duration keepalive, int maxStreams, Duration activationWait, Duration verifyInterval,
                           Duration retryDelay) {
        public Settings {
            keepalive = positive(keepalive, Duration.ofSeconds(15));
            maxStreams = Math.max(1, maxStreams);
            activationWait = positive(activationWait, Duration.ofSeconds(30));
            verifyInterval = positive(verifyInterval, Duration.ofSeconds(1));
            retryDelay = positive(retryDelay, Duration.ofSeconds(1));
        }

        private static Duration positive(Duration value, Duration fallback) {
            return value == null || value.isZero() || value.isNegative() ? fallback : value;
        }
    }

    private final HttpTaskService service;
    private final HttpTaskWaiters waiters;
    private final HttpTaskQueue queue;
    private final HttpTaskSignal signal;
    private final Settings settings;
    private final Semaphore admission;
    private final Set<Stream> streams = ConcurrentHashMap.newKeySet();
    private final AtomicLong ids = new AtomicLong();
    private volatile boolean running = true;

    public HttpTaskStreams(HttpTaskService service, HttpTaskWaiters waiters, HttpTaskQueue queue,
                           HttpTaskSignal signal, Settings settings) {
        this.service = service;
        this.waiters = waiters;
        this.queue = queue;
        this.signal = signal;
        this.settings = settings;
        this.admission = new Semaphore(settings.maxStreams());
        service.onAnswered(this::answered);
    }

    public Settings settings() {
        return settings;
    }

    /** Streams open on this node. */
    public int openCount() {
        return streams.size();
    }

    /**
     * Opens a stream: from now on tasks of {@code topics} are leased to {@code workerId} and pushed to
     * {@code outlet}, never more than {@code maxTasks} unanswered at once.
     *
     * @throws HttpTaskException {@code OVERLOADED} past {@code max-streams}, {@code UNAVAILABLE} while stopping
     */
    public Stream open(String workerId, Set<String> topics, int maxTasks, Duration lease, Outlet outlet) {
        if (!running) {
            throw new HttpTaskException(HttpTaskException.Reason.UNAVAILABLE, "The worker API is shutting down.");
        }
        if (!admission.tryAcquire()) {
            throw new HttpTaskException(HttpTaskException.Reason.OVERLOADED,
                    "Too many task streams are open on this node; retry shortly.");
        }
        var stream = new Stream("s-" + ids.incrementAndGet(), workerId, Set.copyOf(new LinkedHashSet<>(topics)),
                Math.max(1, maxTasks), lease, outlet);
        streams.add(stream);
        try {
            stream.thread = Thread.ofVirtual().name("http-workers-stream-" + stream.id).start(stream::run);
        } catch (RuntimeException | Error e) {
            streams.remove(stream);
            admission.release();
            throw e;
        }
        log.debug("Task stream {} opened for worker {} on {} (max {} task(s))", stream.id, workerId, topics, maxTasks);
        return stream;
    }

    /** Closes every stream and refuses new ones; the tasks they pushed keep their leases. */
    public void stop() {
        running = false;
        var open = new ArrayList<>(streams);
        open.forEach(Stream::close);
        for (var stream : open) {
            var thread = stream.thread;
            if (thread != null) {
                try {
                    thread.join(2_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * The worker is stopping: its streams on this node end now. Until the next ping they would not notice that it
     * hung up, and a task pushed meanwhile would wait for its lease.
     */
    public void deactivate(String workerId) {
        for (var stream : streams) {
            if (stream.workerId.equals(workerId)) {
                stream.close();
            }
        }
    }

    private void answered(String taskId) {
        for (var stream : streams) {
            stream.answered(taskId);
        }
    }

    /** One open stream. */
    public final class Stream {

        private final String id;
        private final String workerId;
        private final Set<String> topics;
        private final int maxTasks;
        private final Duration lease;
        private final Outlet outlet;
        /** Pushed and not known to be answered: task id → lease token. */
        private final Map<String, String> inFlight = new ConcurrentHashMap<>();
        private final Object monitor = new Object();
        private boolean woken;
        private volatile boolean open = true;
        private volatile Thread thread;

        private Stream(String id, String workerId, Set<String> topics, int maxTasks, Duration lease, Outlet outlet) {
            this.id = id;
            this.workerId = workerId;
            this.topics = topics;
            this.maxTasks = maxTasks;
            this.lease = lease;
            this.outlet = outlet;
        }

        public String id() {
            return id;
        }

        public boolean isOpen() {
            return open;
        }

        /** Tasks pushed and not known to be answered. */
        public int inFlight() {
            return inFlight.size();
        }

        /** Ends the stream (the client went away, the response timed out, the node stops). */
        public void close() {
            open = false;
            wake();
        }

        private void answered(String taskId) {
            if (inFlight.remove(taskId) != null) {
                wake();
            }
        }

        private void wake() {
            synchronized (monitor) {
                woken = true;
                monitor.notifyAll();
            }
        }

        private void sleep(long nanos) throws InterruptedException {
            synchronized (monitor) {
                if (!woken && nanos > 0) {
                    var millis = Math.max(1, nanos / 1_000_000);
                    monitor.wait(millis);
                }
                woken = false;
            }
        }

        private void run() {
            CompletableFuture<List<HttpTask>> pending = null;
            var lastSent = System.nanoTime();
            var nextVerify = System.nanoTime();
            var retryAt = 0L;
            try {
                while (open && running) {
                    var now = System.nanoTime();
                    if (inFlight.size() >= maxTasks && now - nextVerify >= 0) {
                        verify();
                        nextVerify = now + settings.verifyInterval().toNanos();
                    }
                    if (pending == null && inFlight.size() < maxTasks && now - retryAt >= 0) {
                        try {
                            pending = waiters.activate(workerId, topics, maxTasks - inFlight.size(), lease,
                                    settings.activationWait());
                            pending.whenComplete((tasks, failure) -> wake());
                        } catch (HttpTaskException refused) {
                            log.debug("Task stream {}: activation refused ({}), retrying in {}", id,
                                    refused.reason(), settings.retryDelay());
                            retryAt = now + settings.retryDelay().toNanos();
                        }
                    }
                    if (pending != null && pending.isDone()) {
                        var tasks = pending.getNow(List.of());
                        pending = null;
                        if (!tasks.isEmpty()) {
                            deliver(tasks);
                            lastSent = System.nanoTime();
                            continue;
                        }
                    }
                    now = System.nanoTime();
                    if (now - lastSent >= settings.keepalive().toNanos()) {
                        outlet.ping();
                        lastSent = now;
                    }
                    var sleep = lastSent + settings.keepalive().toNanos() - now;
                    if (inFlight.size() >= maxTasks) {
                        sleep = Math.min(sleep, nextVerify - now);
                    } else if (pending == null) {
                        sleep = Math.min(sleep, retryAt - now);
                    }
                    sleep(sleep);
                }
            } catch (IOException e) {
                log.debug("Task stream {} of worker {}: the client went away ({})", id, workerId, e.toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                log.warn("Task stream {} of worker {} failed: {}", id, workerId, e.toString());
            } finally {
                open = false;
                withdraw(pending);
                streams.remove(this);
                admission.release();
                outlet.close();
                log.debug("Task stream {} of worker {} closed; {} task(s) it pushed keep their leases", id, workerId,
                        inFlight.size());
            }
        }

        /** Pushes tasks; on a failed push, gives back that one and the rest, and ends the stream. */
        private void deliver(List<HttpTask> tasks) throws IOException {
            for (var i = 0; i < tasks.size(); i++) {
                var task = tasks.get(i);
                if (!open || !running) {
                    giveBack(tasks.subList(i, tasks.size()));
                    return;
                }
                // Counted before it is pushed: a worker may answer before outlet.task returns.
                inFlight.put(task.id(), task.leaseToken());
                try {
                    outlet.task(task);
                } catch (IOException | RuntimeException e) {
                    inFlight.remove(task.id(), task.leaseToken());
                    giveBack(tasks.subList(i, tasks.size()));
                    throw e instanceof IOException io ? io : new IOException(e);
                }
            }
        }

        /** Stops waiting for tasks; any the dispatcher handed over in the same instant are given back. */
        private void withdraw(CompletableFuture<List<HttpTask>> pending) {
            if (pending != null && !pending.complete(List.of())) {
                var tasks = pending.getNow(List.of());
                if (tasks != null && !tasks.isEmpty()) {
                    giveBack(tasks);
                }
            }
        }

        private void giveBack(List<HttpTask> tasks) {
            service.release(List.copyOf(tasks));
            signal.raise();
        }

        /** Drops the tasks that no longer count: answered elsewhere, re-leased, or past their lease. */
        private void verify() {
            var now = service.now();
            for (var entry : inFlight.entrySet()) {
                boolean held;
                try {
                    held = queue.find(entry.getKey())
                            .map(task -> entry.getValue().equals(task.leaseToken()) && task.leasedAt(now))
                            .orElse(false);
                } catch (RuntimeException e) {
                    log.debug("Task stream {}: could not check task {}: {}", id, entry.getKey(), e.toString());
                    continue;
                }
                if (!held) {
                    inFlight.remove(entry.getKey(), entry.getValue());
                }
            }
        }
    }
}
