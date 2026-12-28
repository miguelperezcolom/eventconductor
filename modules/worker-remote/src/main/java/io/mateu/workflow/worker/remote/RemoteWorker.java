package io.mateu.workflow.worker.remote;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.worker.FailureMarkers;
import io.mateu.workflow.worker.api.Cancellations;
import io.mateu.workflow.worker.api.ReplyNotAcceptedException;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.remote.RemoteTaskTransport.LeaseStatus;
import io.mateu.workflow.worker.remote.RemoteTaskTransport.ReplyOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/**
 * Serves tasks from the engine over a {@link RemoteTaskTransport}: asks for as many tasks as it has free
 * slots, runs each through the shared {@link TaskDispatcher} (the same one the embedded and Kafka workers
 * use, so a handler behaves identically), extends the leases of the tasks that are running, and answers.
 *
 * <ul>
 *   <li><b>Concurrency</b>: at most {@code concurrency} tasks run at once; the worker only asks for as many
 *       as it has room for, so a task is never leased to a worker that cannot start it.</li>
 *   <li><b>Heartbeats</b>: every {@code heartbeatInterval} each running task's lease is extended by
 *       {@code lease}. A task the engine cancelled — or whose lease was lost — is flagged: the handler sees
 *       {@code TaskContext.isCancelled()} and the dispatcher does not report it.</li>
 *   <li><b>Replies</b>: retried with back-off while the engine is unavailable (the lease keeps being
 *       extended meanwhile, so the task stays ours); dropped when the engine no longer wants them. A reply
 *       that never gets through leaves the task to its lease, which expires and redelivers it.</li>
 *   <li><b>A completion the engine refuses for what it carries</b> (an output over the engine's input limits,
 *       a message too large for the channel) is not left to its lease: the task would come back, the handler
 *       would run again and produce the same output, for ever. The worker reports the task <b>failed</b>
 *       instead, finally (the step's retries are not spent on it), with the refusal as the reason. An engine
 *       that fails such a task itself (it answers 422 {@code REJECTED}) then says the task is gone, which is
 *       fine; an older one only refuses, and this is what ends the task.</li>
 *   <li><b>Engine down</b>: receiving is retried with exponential back-off and jitter; the worker logs when
 *       it loses and regains the engine, not every attempt.</li>
 *   <li><b>Shutdown</b> ({@link #stop()}): ends its long-poll on the engine (2.51) or tells it to push nothing more, gives back what arrives
 *       after that, lets running tasks finish for up to
 *       {@code shutdownGrace} (still heartbeating them), then interrupts what is left — their leases expire
 *       and the engine hands them to another worker.</li>
 * </ul>
 *
 * Plain object: no Spring here, see {@code WorkerRemoteAutoConfiguration} for the wiring.
 */
public final class RemoteWorker {

    private static final Logger log = LoggerFactory.getLogger(RemoteWorker.class);

    /** How the worker behaves; see {@code RemoteWorkerProperties} for each setting's meaning and default. */
    public record Settings(String workerId, List<String> topics, int concurrency, Duration pollWait, Duration lease,
                           Duration heartbeatInterval, Duration backoffInitial, Duration backoffMax,
                           int replyAttempts, Duration shutdownGrace) {

        public Settings {
            Objects.requireNonNull(workerId, "workerId");
            topics = List.copyOf(topics);
            if (topics.isEmpty()) {
                throw new IllegalArgumentException("A remote worker needs at least one topic to serve.");
            }
            if (concurrency < 1) {
                throw new IllegalArgumentException("concurrency must be at least 1");
            }
            if (lease.toMillis() < 1000) {
                throw new IllegalArgumentException("lease must be at least 1s");
            }
            if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
                heartbeatInterval = lease.dividedBy(3);
            }
            if (heartbeatInterval.compareTo(lease) >= 0) {
                throw new IllegalArgumentException("heartbeat-interval (" + heartbeatInterval
                        + ") must be shorter than the lease (" + lease + "), or the lease expires between beats");
            }
            replyAttempts = Math.max(1, replyAttempts);
        }
    }

    private final RemoteTaskTransport transport;
    private final Settings settings;
    private final TaskDispatcher dispatcher;

    private final Map<String, InFlight> inFlight = new ConcurrentHashMap<>();
    private final Set<String> cancelled = ConcurrentHashMap.newKeySet();
    private final Semaphore slots;
    private final AtomicInteger served = new AtomicInteger();

    private volatile boolean running;
    private volatile boolean engineDown;
    /** Past the shutdown grace: whatever the interrupted tasks would still report is not sent. */
    private volatile boolean abandoning;
    /** The poller is inside {@code transport.receive}: there is a long-poll for the engine to end. */
    private volatile boolean receiving;
    private volatile CountDownLatch stopping = new CountDownLatch(0);
    private Thread poller;
    private ExecutorService tasks;
    private ScheduledExecutorService heartbeats;

    /**
     * @param dispatcherFactory builds the dispatcher over this worker's reply sink and cancellations — so the
     *                          application's registry, strictness, tracing and encryption settings apply
     */
    public RemoteWorker(RemoteTaskTransport transport, Settings settings,
                        BiFunction<TaskReplySink, Cancellations, TaskDispatcher> dispatcherFactory) {
        this.transport = transport;
        this.settings = settings;
        this.slots = new Semaphore(settings.concurrency());
        this.dispatcher = dispatcherFactory.apply(new Sink(), new LeaseCancellations());
    }

    // -- lifecycle ---------------------------------------------------------------------------------------

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        abandoning = false;
        stopping = new CountDownLatch(1);
        transport.start(this::cancel);
        var taskThreads = new AtomicInteger();
        tasks = Executors.newFixedThreadPool(settings.concurrency(), runnable -> {
            var thread = new Thread(runnable, "ec-remote-task-" + taskThreads.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        heartbeats = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "ec-remote-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        var tick = Math.max(50, Math.min(1000, settings.heartbeatInterval().toMillis() / 4));
        heartbeats.scheduleWithFixedDelay(this::beatDue, tick, tick, TimeUnit.MILLISECONDS);
        // Not a daemon: a remote worker application usually has no web server, and this thread is what keeps
        // its JVM alive (as a Kafka listener container does) until the context is closed.
        poller = new Thread(this::pollLoop, "ec-remote-poller");
        poller.setDaemon(false);
        poller.start();
        log.info("EventConductor remote worker '{}' started: topics {} via {}, up to {} task(s) at once, lease {}, "
                        + "heartbeat every {}", settings.workerId(), settings.topics(), transport.describe(),
                settings.concurrency(), settings.lease(), settings.heartbeatInterval());
    }

    /**
     * Stops asking for tasks, lets the running ones finish for up to {@code shutdownGrace}, then gives up on
     * the rest (their leases expire and the engine redelivers them) and closes the transport.
     */
    public void stop() {
        Thread pollerThread;
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            stopping.countDown();
            pollerThread = poller;
        }
        // The engine is holding our long-poll: end it there, or it may lease a task to a request this worker no
        // longer reads, and that task waits for its lease to expire. The poller gets an empty answer (or what was
        // leased in the same instant, which it runs) and leaves; interrupting it is the fallback. An engine that pushes
        // is told even when the poller waits for a free slot: the next task to finish would bring another one.
        try {
            var waiting = receiving;
            if (waiting || transport.pushes()) {
                transport.deactivate();
            }
            if (waiting) {
                join(pollerThread, Duration.ofSeconds(2));
            }
        } catch (RemoteTransportException | RuntimeException e) {
            log.debug("Could not deactivate worker '{}' on the engine: {}", settings.workerId(), e.toString());
        }
        pollerThread.interrupt();
        join(pollerThread, Duration.ofSeconds(5));
        tasks.shutdown();
        var waiting = inFlight.size();
        if (waiting > 0) {
            log.info("Remote worker '{}' stopping: waiting up to {} for {} running task(s)", settings.workerId(),
                    settings.shutdownGrace(), waiting);
        }
        boolean finished;
        try {
            finished = tasks.awaitTermination(settings.shutdownGrace().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }
        if (!finished) {
            log.warn("Remote worker '{}': {} task(s) still running after the shutdown grace of {}; they are "
                            + "interrupted and their leases left to expire, so the engine hands them to another worker",
                    settings.workerId(), inFlight.size(), settings.shutdownGrace());
            // Nothing is acknowledged for a task that did not finish: an interrupted handler usually throws, which
            // the dispatcher would turn into a failure (spending one of the step's retries). Its lease expires
            // instead and the engine redelivers it, as if this worker had crashed.
            abandoning = true;
            tasks.shutdownNow();
        }
        heartbeats.shutdownNow();
        try {
            transport.close();
        } catch (RuntimeException e) {
            log.debug("Closing the transport failed", e);
        }
        log.info("EventConductor remote worker '{}' stopped after serving {} task(s)", settings.workerId(),
                served.get());
    }

    public boolean isRunning() {
        return running;
    }

    /** Tasks being run right now. */
    public int inFlight() {
        return inFlight.size();
    }

    /** Whether the last attempt to receive tasks failed to reach the engine. */
    public boolean engineUnavailable() {
        return engineDown;
    }

    public Settings settings() {
        return settings;
    }

    // -- receiving ---------------------------------------------------------------------------------------

    private void pollLoop() {
        var failures = 0;
        while (running) {
            int room;
            try {
                slots.acquire();
            } catch (InterruptedException e) {
                return;
            }
            room = 1 + slots.drainPermits();
            List<RemoteTask> received;
            try {
                receiving = true;
                received = transport.receive(settings.topics(), room, settings.lease(), settings.pollWait());
            } catch (InterruptedException e) {
                receiving = false;
                slots.release(room);
                return;
            } catch (RemoteTransportException | RuntimeException e) {
                receiving = false;
                slots.release(room);
                if (!running) {
                    return;
                }
                failures++;
                var delay = e instanceof RemoteTransportException rte && rte.retryAfter() != null
                        ? rte.retryAfter() : backoff(failures);
                unreachable(e, failures, delay);
                if (pause(delay)) {
                    return;
                }
                continue;
            }
            receiving = false;
            if (engineDown) {
                engineDown = false;
                log.info("Remote worker '{}' reached the engine again ({}) after {} failed attempt(s)",
                        settings.workerId(), transport.describe(), failures);
            }
            failures = 0;
            var accepted = Math.min(received.size(), room);
            if (received.size() > room) {
                // A transport must not hand out more than asked; the extra are given back.
                log.warn("The transport returned {} task(s) for {} free slot(s); the extra are given back",
                        received.size(), room);
                received.subList(room, received.size()).forEach(this::giveBack);
            }
            slots.release(room - accepted);
            for (var i = 0; i < accepted; i++) {
                submit(received.get(i));
            }
        }
    }

    private void unreachable(Exception e, int failures, Duration delay) {
        var authProblem = e instanceof RemoteTransportException rte && !rte.retryable();
        if (!engineDown || failures == 1) {
            engineDown = true;
            if (authProblem) {
                log.error("Remote worker '{}' was refused by the engine ({}): {} — check the url, api-key and "
                        + "headers; retrying in {}", settings.workerId(), transport.describe(), e.getMessage(), delay);
            } else {
                log.warn("Remote worker '{}' cannot reach the engine ({}): {} — retrying with back-off "
                        + "(next in {})", settings.workerId(), transport.describe(), e.getMessage(), delay);
            }
        } else if (failures % 20 == 0) {
            log.warn("Remote worker '{}' still cannot reach the engine after {} attempts: {}",
                    settings.workerId(), failures, e.getMessage());
        } else {
            log.debug("Receive attempt {} failed: {}; retrying in {}", failures, e.getMessage(), delay);
        }
    }

    /** Waits, or returns true at once when the worker is stopping. */
    private boolean pause(Duration delay) {
        try {
            return stopping.await(delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return true;
        }
    }

    Duration backoff(int failures) {
        var initial = Math.max(1, settings.backoffInitial().toMillis());
        var max = Math.max(initial, settings.backoffMax().toMillis());
        var exponent = Math.min(30, failures - 1);
        var delay = Math.min(max, initial * (1L << exponent));
        // Half to full delay: workers that lost the engine together do not come back together.
        return Duration.ofMillis(delay / 2 + ThreadLocalRandom.current().nextLong(delay / 2 + 1));
    }

    private void submit(RemoteTask task) {
        var entry = new InFlight(task, System.nanoTime() + settings.heartbeatInterval().toNanos());
        inFlight.put(task.id(), entry);
        try {
            tasks.execute(() -> run(entry));
        } catch (RuntimeException rejected) {
            // Stopping: given back, so the engine hands it to another worker now.
            inFlight.remove(task.id(), entry);
            slots.release();
            log.info("Task {} arrived while stopping; it is given back to the engine", task.describe());
            giveBack(task);
        }
    }

    /** A task this worker will not run: back to the engine, or, if that fails, left to its lease. */
    private void giveBack(RemoteTask task) {
        try {
            transport.release(task);
        } catch (RemoteTransportException | RuntimeException e) {
            log.info("Could not give back task {} ({}); its lease will expire and the engine will redeliver it",
                    task.describe(), e.getMessage());
        }
    }

    private void run(InFlight entry) {
        var task = entry.task;
        try {
            log.debug("Running task {} of process {}", task.describe(), task.processId());
            dispatcher.dispatch(task.toRequested(), null);
        } catch (ReplyNotAcceptedException e) {
            log.warn("Task {}: {} — its lease will expire and the engine will redeliver it", task.describe(),
                    e.getMessage());
        } catch (RuntimeException e) {
            log.error("Task {} could not be run; its lease will expire and the engine will redeliver it",
                    task.describe(), e);
        } finally {
            served.incrementAndGet();
            inFlight.remove(task.id(), entry);
            cancelled.remove(task.id());
            slots.release();
        }
    }

    // -- leases ------------------------------------------------------------------------------------------

    private void beatDue() {
        try {
            var now = System.nanoTime();
            for (var entry : inFlight.values()) {
                if (entry.nextBeat - now <= 0 && !cancelled.contains(entry.task.id())) {
                    entry.nextBeat = now + settings.heartbeatInterval().toNanos();
                    beat(entry.task);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Heartbeat round failed", e);
        }
    }

    private void beat(RemoteTask task) {
        try {
            var status = transport.extend(task, settings.lease());
            switch (status) {
                case CANCELLED -> {
                    log.info("Task {} was cancelled by the engine: the handler is told and nothing is reported",
                            task.describe());
                    cancel(task.id());
                }
                case LOST -> {
                    log.warn("Task {} is no longer ours (lease lost or task gone): nothing will be reported",
                            task.describe());
                    cancel(task.id());
                }
                case ACTIVE -> log.trace("Lease of task {} extended", task.describe());
            }
        } catch (RemoteTransportException e) {
            // The lease has slack (a beat every third of it by default): keep trying on the next round.
            log.warn("Could not extend the lease of task {}: {}", task.describe(), e.getMessage());
        }
    }

    private void cancel(String taskId) {
        if (inFlight.containsKey(taskId)) {
            cancelled.add(taskId);
        }
    }

    // -- replies -----------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface Reply {
        ReplyOutcome send(RemoteTask task) throws RemoteTransportException;
    }

    private void reply(TaskExecutionRequested requested, String what, Reply reply) {
        var entry = inFlight.get(requested.taskExecutionId());
        if (entry == null) {
            log.warn("No running task {} to send the {} of; dropped", requested.taskExecutionId(), what);
            return;
        }
        var task = entry.task;
        if (abandoning) {
            log.info("Task {} was interrupted by the shutdown; its {} is not sent and its lease left to expire",
                    task.describe(), what);
            return;
        }
        RemoteTransportException last = null;
        for (var attempt = 1; attempt <= settings.replyAttempts(); attempt++) {
            if (cancelled.contains(task.id())) {
                log.info("Task {} was cancelled; its {} is not sent", task.describe(), what);
                return;
            }
            try {
                var outcome = reply.send(task);
                if (outcome == ReplyOutcome.GONE) {
                    log.info("The engine no longer wants the {} of task {} (answered, cancelled or a newer "
                            + "attempt); dropped", what, task.describe());
                } else {
                    log.debug("Task {} {}", task.describe(), what);
                }
                return;
            } catch (RemoteTransportException e) {
                last = e;
                if (!e.retryable()) {
                    break;
                }
                if (attempt < settings.replyAttempts()) {
                    var delay = e.retryAfter() != null ? e.retryAfter() : backoff(attempt);
                    log.warn("Could not send the {} of task {} ({}); retry {} in {}", what, task.describe(),
                            e.getMessage(), attempt, delay);
                    try {
                        Thread.sleep(delay.toMillis());
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        if (last != null && last.invalid()) {
            throw new RefusedReply("the engine refused its " + what + " (" + last.getMessage() + ")", last);
        }
        throw new ReplyNotAcceptedException("the engine did not take its " + what
                + (last == null ? "" : " (" + last.getMessage() + ")"), last);
    }

    /** A reply refused for what it carries: sending it again, on this delivery or the next, cannot work. */
    private static final class RefusedReply extends ReplyNotAcceptedException {
        RefusedReply(String message, RemoteTransportException cause) {
            super(message, cause);
        }
    }

    /** Longest refusal quoted in the failure that replaces a refused completion: the failure itself must fit. */
    private static final int MAX_REFUSAL_LENGTH = 2_000;

    static String refusedCompletionReason(String refusal) {
        var why = refusal == null ? "" : refusal;
        if (why.length() > MAX_REFUSAL_LENGTH) {
            why = why.substring(0, MAX_REFUSAL_LENGTH) + "…";
        }
        return FailureMarkers.nonRetryable("WORKER_REPLY_REJECTED: the task ran, but the engine refused its "
                + "completion and would refuse it again: " + why);
    }

    /**
     * Sends a mid-task report (2.50) once, best effort: never retried, never thrown — a log line, a resource or a
     * variable update the engine does not take is not worth delaying the task, let alone failing it.
     */
    private void report(TaskExecutionRequested requested, String what, Reply report, boolean important) {
        var entry = inFlight.get(requested.taskExecutionId());
        if (entry == null || abandoning || cancelled.contains(entry.task.id())) {
            return;
        }
        try {
            var outcome = report.send(entry.task);
            if (outcome == ReplyOutcome.GONE) {
                log.debug("The engine no longer wants the {} of task {}; dropped", what, entry.task.describe());
            }
        } catch (RemoteTransportException | RuntimeException e) {
            if (important) {
                log.warn("Task {}: the engine did not take its {} ({}); dropped — the completion still reports "
                        + "the task's outputs", entry.task.describe(), what, e.getMessage());
            } else {
                log.info("Task {}: the engine did not take its {} ({}); dropped", entry.task.describe(), what,
                        e.getMessage());
            }
        }
    }

    private final class Sink implements TaskReplySink {

        @Override
        public void logged(TaskExecutionRequested requested, io.mateu.workflow.dtos.MessageType type, String message) {
            report(requested, "log line", task -> transport.log(task, type, message), false);
        }

        @Override
        public void resourceCreated(TaskExecutionRequested requested, String name, String url) {
            report(requested, "resource '" + name + "'", task -> transport.resource(task, name, url), false);
        }

        @Override
        public void variablesUpdated(TaskExecutionRequested requested, List<Variable> variables) {
            report(requested, "variable update", task -> transport.variables(task, variables), true);
        }

        @Override
        public void running(TaskExecutionRequested requested) {
            var entry = inFlight.get(requested.taskExecutionId());
            if (entry != null && !cancelled.contains(entry.task.id())) {
                // Progress is a heartbeat now: it pushes the lease out and learns of a cancellation early.
                entry.nextBeat = System.nanoTime() + settings.heartbeatInterval().toNanos();
                beat(entry.task);
            }
        }

        @Override
        public void completed(TaskExecutionRequested requested, List<Variable> variables) {
            try {
                reply(requested, "completion", task -> transport.complete(task, variables));
            } catch (RefusedReply refused) {
                // Leaving it to its lease would run the handler again, to the same refusal. The task is failed.
                var cause = (RemoteTransportException) refused.getCause();
                log.error("Task {}: {} — the task is reported failed instead", requested.taskExecutionId(),
                        refused.getMessage());
                var reason = refusedCompletionReason(cause.getMessage());
                reply(requested, "failure (its completion was refused)", task -> transport.fail(task, reason));
            }
        }

        @Override
        public void failed(TaskExecutionRequested requested, List<Variable> variables, String reason) {
            if (variables != null && !variables.isEmpty()) {
                log.debug("Task {}: the {} variable(s) reported with the failure are not carried by this transport",
                        requested.taskExecutionId(), variables.size());
            }
            log.info("Task {} failed: {}", requested.taskExecutionId(), reason);
            reply(requested, "failure", task -> transport.fail(task, reason));
        }
    }

    private final class LeaseCancellations implements Cancellations {

        @Override
        public boolean claim(String taskExecutionId) {
            return cancelled.contains(taskExecutionId);
        }

        @Override
        public boolean isCancelled(String taskExecutionId) {
            return cancelled.contains(taskExecutionId);
        }
    }

    private static final class InFlight {
        final RemoteTask task;
        volatile long nextBeat;

        InFlight(RemoteTask task, long nextBeat) {
            this.task = task;
            this.nextBeat = nextBeat;
        }
    }

    private static void join(Thread thread, Duration timeout) {
        try {
            thread.join(timeout.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
