package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.EmbeddedTaskExecutor;
import io.mateu.workflow.application.services.EventDelivery;
import io.mateu.workflow.application.services.EventFailures;
import io.mateu.workflow.application.services.UnstoredAnswer;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hands a task to the embedded worker.
 *
 * <p>Two things happen here that decide whether a blocking or throwing worker stops one step or
 * the whole engine.
 *
 * <h2>Where the worker runs</h2>
 *
 * <p>By default, on the calling thread. In {@code memory} persistence that thread belongs to
 * whoever moved the process (the request thread, the timeout scheduler); in {@code jpa} it is
 * {@code embedded-outbox-relay}, the single thread that drains the outbox — which is to say the
 * only thread advancing <em>every</em> process in the JVM. A worker that blocks there stops all
 * of them: no step-over runs, no process created afterwards ever starts, and its steps sit in
 * {@code CREATED} looking as if their preconditions were never met.
 *
 * <p>Set {@code workflow.embedded.worker-threads} above zero and the task is handed to a bounded
 * pool instead, leaving the caller free. What that costs, and why it is not the default:
 *
 * <ul>
 *   <li><b>Delivery stops meaning completion.</b> Inline, the outbox row is marked {@code Sent}
 *       only once the worker returned, so a crash mid-task redelivers it. Through a pool,
 *       {@code Sent} means handed off — the same thing it means in {@code kafka} mode, where
 *       publishing reaches a broker and not a finished task. A task lost to a crash after the
 *       handoff is recovered by the step's own {@code timeout}, so give ACTION steps one (or set
 *       {@code workflow.default-step-timeout-ms}) before turning this on.</li>
 *   <li><b>Redelivery stops retrying the worker.</b> Inline, a retryable failure propagates and
 *       the relay re-dispatches next cycle. Off-thread there is no one left to propagate to, so
 *       the step is failed instead and the normal retry/compensation pipeline takes over.</li>
 *   <li><b>Tasks of one process can overlap.</b> Reporting stays serialised by the process lock,
 *       but a worker written for embedded/memory can no longer assume it is called one at a
 *       time.</li>
 * </ul>
 *
 * <p>A full pool rejects rather than queues without bound, and the rejection is classified
 * retryable ({@link EventFailures}), so the outbox holds the message and offers it again — the
 * backpressure ends up where there is somewhere to put it.
 *
 * <h2>What happens when the worker throws</h2>
 *
 * <p>The step is failed, in both modes. It used to be that an exception escaping a worker left
 * the {@code StepExecution} exactly as it was — {@code PENDING}, with the outbox row parked as
 * {@code Error} — so a step whose worker threw waited for a reply that was never coming, and
 * without a {@code timeout} nothing would ever look at it again. An unhandled throw is not a
 * reported failure, but it is a failure, and the engine now records it as one so retries and
 * compensation engage.
 *
 * <p>The exception to that is a retryable failure on the calling thread: the database being
 * unreachable says nothing about the step, and the message is worth redelivering rather than
 * turning into a failed step, so it is rethrown as before.
 */
@Service
@ConditionalOnProperty(name = "workflow.mode", havingValue = "embedded", matchIfMissing = true)
@Slf4j
public class EmbeddedDownstreamEventPublisher implements DownstreamEventPublisher {

    private final EmbeddedTaskExecutor embeddedTaskExecutor;
    private final UpdateStepExecutionUseCase updateStepExecution;
    private final int workerThreads;
    private final int queueCapacity;
    private final long shutdownGraceMillis;

    /** Null when dispatch is inline, which is the default. */
    private volatile ThreadPoolExecutor executor;

    /** Workers over HTTP: asked first, takes the tasks of the topics served over HTTP. */
    private org.springframework.beans.factory.ObjectProvider<HttpWorkerRouter> httpWorkers;

    private io.mateu.workflow.application.services.VariableProtection protection =
            io.mateu.workflow.application.services.VariableProtection.none();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void protection(io.mateu.workflow.application.services.VariableProtection protection) {
        this.protection = protection;
    }

    /**
     * Modules in this JVM that serve some tasks themselves — the forms engine's USER_TASKs — asked after
     * the HTTP workers and before the {@link EmbeddedTaskExecutor}.
     */
    private org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.inprocess.InProcessTaskRoute> routes;

    @org.springframework.beans.factory.annotation.Autowired
    void routes(org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.inprocess.InProcessTaskRoute> routes) {
        this.routes = routes;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void httpWorkers(org.springframework.beans.factory.ObjectProvider<HttpWorkerRouter> httpWorkers) {
        this.httpWorkers = httpWorkers;
    }

    /** Tells the operator when the database takes no writes. Optional: an instance built by hand has none. */
    private io.mateu.workflow.application.services.DatabaseWritesWatch writesWatch;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void writesWatch(io.mateu.workflow.application.services.DatabaseWritesWatch writesWatch) {
        this.writesWatch = writesWatch;
    }

    private void observe(Throwable failure) {
        if (writesWatch != null) {
            writesWatch.observe(failure);
        }
    }

    public EmbeddedDownstreamEventPublisher(
            EmbeddedTaskExecutor embeddedTaskExecutor,
            // @Lazy because the host's worker is itself built with the use case this publisher
            // needs, and asking for both eagerly closes the circle through the application's own
            // beans rather than through any of the engine's.
            @Lazy UpdateStepExecutionUseCase updateStepExecution,
            @Value("${workflow.embedded.worker-threads:0}") int workerThreads,
            @Value("${workflow.embedded.worker-queue-capacity:1000}") int queueCapacity,
            @Value("${workflow.embedded.worker-shutdown-grace-ms:10000}") long shutdownGraceMillis) {
        this.embeddedTaskExecutor = embeddedTaskExecutor;
        this.updateStepExecution = updateStepExecution;
        this.workerThreads = workerThreads;
        this.queueCapacity = queueCapacity;
        this.shutdownGraceMillis = shutdownGraceMillis;
    }

    @PostConstruct
    void start() {
        if (workerThreads <= 0) {
            log.debug("Embedded task dispatch is inline: a worker that blocks holds up the thread "
                    + "that dispatched it. Set workflow.embedded.worker-threads to hand tasks to a "
                    + "pool instead.");
            return;
        }
        var threadNumber = new AtomicInteger();
        // A priority queue (2.33): a waiting task of a higher step priority is picked first, equal ones in
        // the order they came. Unbounded by itself, so the capacity is enforced in publish().
        executor = new ThreadPoolExecutor(workerThreads, workerThreads,
                0L, TimeUnit.MILLISECONDS,
                new java.util.concurrent.PriorityBlockingQueue<Runnable>(Math.max(1, Math.min(queueCapacity, 1024))),
                runnable -> {
                    var thread = new Thread(runnable, "embedded-worker-" + threadNumber.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        log.info("Embedded task dispatch runs on {} worker thread(s), queue capacity {}",
                workerThreads, Math.max(1, queueCapacity));
    }

    /**
     * Lets in-flight tasks finish before the context goes away. A worker killed mid-task leaves a
     * step it will never report on, which is exactly the state this class exists to stop producing.
     */
    @PreDestroy
    void stop() {
        reports.shutdown();
        // Their answers go with this node: their events are kept, for another one to deliver.
        for (var task : List.copyOf(untold)) {
            if (untold.remove(task)) {
                task.over(false);
            }
        }
        var pool = executor;
        if (pool == null) {
            return;
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(shutdownGraceMillis, TimeUnit.MILLISECONDS)) {
                log.warn("Embedded workers did not finish within {}ms; {} task(s) abandoned",
                        shutdownGraceMillis, pool.shutdownNow().size());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
    }

    /** Stamps every task with who its process runs for (see ProcessInitiators). Optional: absent, tasks go without. */
    private org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.ProcessInitiators> initiators;

    @org.springframework.beans.factory.annotation.Autowired
    void initiators(org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.ProcessInitiators> initiators) {
        this.initiators = initiators;
    }

    /** Signs every task last, after its initiator is stamped and its variables sealed (see TaskAssertions). */
    private org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.infra.security.TaskAssertions> taskAssertions;

    @org.springframework.beans.factory.annotation.Autowired
    void taskAssertions(org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.infra.security.TaskAssertions> assertions) {
        this.taskAssertions = assertions;
    }

    private DomainEvent asserted(DomainEvent event, String topic) {
        var found = taskAssertions == null ? null : taskAssertions.getIfAvailable();
        return found == null ? event : found.sign(event, topic);
    }

    private DomainEvent stamped(DomainEvent event) {
        var found = initiators == null ? null : initiators.getIfAvailable();
        return found == null ? event : found.stamp(event);
    }

    @Override
    public void publish(DomainEvent event, String topic) {
        event = stamped(event);
        // An HTTP worker is out of process: what it leases is sealed. The embedded executor below is this
        // JVM — the engine's own trust boundary — and gets the task in clear.
        if (HttpWorkerRouter.taken(httpWorkers, event, topic, protection::sealEvent)) {
            return;
        }
        if (takenByRoute(event, topic)) {
            return;
        }
        // Otherwise topic is ignored, and that is the mode rather than an omission: embedded dispatch has
        // one EmbeddedTaskExecutor and no transport to route over, so every task goes to it
        // whatever its step names. Routing to several in-process pools would be a different
        // feature from naming a destination.
        //
        // Cancellations (and any future downstream event type) also flow through here;
        // casting blindly would throw ClassCastException on TaskCancellationRequested.
        // Embedded executors run in this JVM, so there is no remote in-flight work to cancel.
        if (!(asserted(event, topic) instanceof TaskExecutionRequested request)) {
            log.debug("Ignoring downstream event {} in embedded mode", event.getClass().getSimpleName());
            return;
        }
        var pool = executor;
        if (pool == null) {
            executeInline(request);
            return;
        }
        // A rejection here propagates: it is classified retryable, so the message stays in the
        // outbox and is offered again once the pool has room.
        if (pool.getQueue().size() >= Math.max(1, queueCapacity)) {
            throw new java.util.concurrent.RejectedExecutionException("Embedded worker queue is full ("
                    + queueCapacity + " tasks waiting)");
        }
        pool.execute(new Prioritized(request.effectivePriority(), sequence.getAndIncrement(),
                () -> executeOffTheCallingThread(new Waiting(request, null))));
    }

    private boolean takenByRoute(DomainEvent event, String topic) {
        if (routes == null) {
            return false;
        }
        return routes.orderedStream().anyMatch(route -> route.take(event, topic));
    }

    private final java.util.concurrent.atomic.AtomicLong sequence = new java.util.concurrent.atomic.AtomicLong();

    /** A queued task: higher priority first, then first come. */
    record Prioritized(int priority, long sequence, Runnable task) implements Runnable, Comparable<Prioritized> {
        @Override
        public void run() {
            task.run();
        }

        @Override
        public int compareTo(Prioritized other) {
            int byPriority = Integer.compare(other.priority, priority);
            return byPriority != 0 ? byPriority : Long.compare(sequence, other.sequence);
        }
    }

    /**
     * The inline run this thread is in the middle of, if any.
     *
     * <p>A worker that answers inline moves its process on before it returns, and the next step is
     * dispatched — here — from inside that answer. Running that step's worker there as well put every
     * step of a synchronous flow on top of the one before: about a hundred steps deep the thread ran out
     * of stack, and the process stayed {@code RUNNING} with a step nothing would ever answer. So a
     * dispatch that arrives while a worker is running on this thread waits for that worker to return,
     * and the frame that started the run executes it: the stack stays as deep as one step whatever the
     * flow's length.
     */
    private final ThreadLocal<InlineRun> inlineRun = new ThreadLocal<>();

    /**
     * A task waiting for its turn, and the delivery that dispatched it: a store that would forget the event keeps it
     * until the task has run, so a node that dies meanwhile does not take the task with it. Null when there is none.
     */
    private record Waiting(TaskExecutionRequested request, EventDelivery.Postponed delivery) {

        void over(boolean done) {
            if (delivery == null) {
                return;
            }
            try {
                delivery.over(done);
            } catch (RuntimeException e) {
                // Delivered again, it finds the task done.
                log.warn("Could not record that the task of step execution {} has run: {}", request.taskExecutionId(), e.toString());
            }
        }
    }

    /** The tasks waiting for the worker this thread is running to return. */
    private static final class InlineRun {
        /** What is left to run, next first. */
        private final java.util.ArrayDeque<Waiting> waiting = new java.util.ArrayDeque<>();
        /** What the task being run has dispatched so far, in the order it did. */
        private final java.util.ArrayList<Waiting> dispatched = new java.util.ArrayList<>();

        /**
         * The next task. Those the last one dispatched go ahead of the ones that were already waiting:
         * that is the order they ran in when each was executed where it was dispatched — a branch, and
         * everything after it that answers inline, before its sibling.
         */
        private Waiting next() {
            for (int i = dispatched.size() - 1; i >= 0; i--) {
                waiting.addFirst(dispatched.get(i));
            }
            dispatched.clear();
            return waiting.pollFirst();
        }
    }

    /** One run of a worker. A step sent again on purpose is another attempt, or another invocation. */
    private record Run(String stepExecutionId, Integer attempt, String invocationId) {
        static Run of(TaskExecutionRequested request) {
            return new Run(request.taskExecutionId(), request.attempt(), request.invocationId());
        }
    }

    /** As many as one pass of the outbox leaves unanswered; past them the oldest goes, and its worker runs again. */
    private static final int MAX_OWED = 100;

    /**
     * What the workers run inline answered and the store could not take. Their events stay in the outbox and are
     * delivered again: the answer is told then, rather than the work done once more.
     */
    private final java.util.Map<Run, UpdateStepExecutionCommand> owed = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>() {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<Run, UpdateStepExecutionCommand> eldest) {
                    return size() > MAX_OWED;
                }
            });

    /** Runs the task's worker or, when it already ran and its answer is owed, tells that. */
    private void runOrTellAgain(TaskExecutionRequested request) {
        var answer = owed.get(Run.of(request));
        if (answer == null) {
            embeddedTaskExecutor.execute(request);
            return;
        }
        log.info("Step '{}' of process {} was done already; storing its answer", request.stepId(), request.processId());
        updateStepExecution.handle(answer);
    }

    private void executeInline(TaskExecutionRequested request) {
        var running = inlineRun.get();
        if (running != null) {
            running.dispatched.add(new Waiting(request, EventDelivery.postpone()));
            return;
        }
        var run = new InlineRun();
        inlineRun.set(run);
        Throwable retryable = null;
        try {
            try (var unstored = UnstoredAnswer.whileRunning(request.taskExecutionId())) {
                Throwable failure = null;
                try {
                    runOrTellAgain(request);
                } catch (Throwable thrown) {
                    failure = thrown;
                }
                if (failure != null && unstored.isRetryable(failure)) {
                    if (unstored.get() != null) {
                        owed.put(Run.of(request), unstored.get());
                    }
                    // The environment, not the step. It goes up so the message is redelivered — once
                    // the tasks this one had already set in motion have run, which nothing else will do.
                    retryable = failure;
                } else if (failure != null) {
                    owed.remove(Run.of(request));
                    failStep(new Waiting(request, null), failure);
                } else {
                    owed.remove(Run.of(request));
                    if (unstored.get() != null) {
                        // The worker kept the failure to itself, so its event is over: nobody else will tell this.
                        report(new Waiting(request, null), unstored.get(), FIRST_REPORT_DELAY_MS);
                    }
                }
            }
            for (var next = run.next(); next != null; next = run.next()) {
                // Its dispatch returned long ago, so there is no one to hand a retryable failure back to: like a
                // task run off the calling thread, every failure is the step's — unless its event is still kept.
                executeOffTheCallingThread(next);
            }
        } finally {
            inlineRun.remove();
        }
        if (retryable != null) {
            throw sneaky(retryable);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneaky(Throwable failure) throws T {
        throw (T) failure;
    }

    /**
     * Runs the task and says when it is over: once how it ended is stored, not before. Until then the event that
     * dispatched it is kept, where there is one, and a node that stops leaves the task to be run again.
     */
    private void executeOffTheCallingThread(Waiting task) {
        var request = task.request();
        try (var unstored = UnstoredAnswer.whileRunning(request.taskExecutionId())) {
            Throwable failure = null;
            try {
                embeddedTaskExecutor.execute(request);
            } catch (Throwable thrown) {
                failure = thrown;
            }
            if (unstored.get() != null && (failure == null || unstored.isRetryable(failure))) {
                // The worker did its work and said how it ended; it is the store that was away. Failing the step
                // for that would undo, or repeat, what was done: its answer is told again until the store takes it.
                log.warn("The answer of step '{}' of process {} could not be stored yet; it is kept and told again",
                        request.stepId(), request.processId());
                report(task, unstored.get(), FIRST_REPORT_DELAY_MS);
            } else if (failure != null && task.delivery() != null && unstored.isRetryable(failure)) {
                // The environment, not the step.
                log.warn("The task of step execution {} could not be done now; it will be delivered again",
                        request.taskExecutionId(), failure);
                task.over(false);
            } else if (failure != null) {
                // Nothing above this frame belongs to the dispatch any more — the message was
                // delivered the moment it was queued — so every failure has to become the step's.
                failStep(task, failure);
            } else {
                task.over(true);
            }
        }
    }

    private void failStep(Waiting task, Throwable failure) {
        var request = task.request();
        log.error("Embedded worker threw while executing step '{}' of process {}; failing the step "
                        + "execution {}", request.stepId(), request.processId(),
                request.taskExecutionId(), failure);
        report(task, new UpdateStepExecutionCommand(
                request.taskExecutionId(),
                List.of(),
                describe(failure),
                StepExecutionStatus.ERROR, false, request.attempt(), request.invocationId(), false, null), FIRST_REPORT_DELAY_MS);
    }

    /** The tasks whose outcome waits to be told again. */
    private final java.util.Set<Waiting> untold = java.util.Collections.newSetFromMap(
            java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>()));

    private static final long FIRST_REPORT_DELAY_MS = 500;
    private static final long MAX_REPORT_DELAY_MS = 30_000;

    /**
     * How many processes have such outcomes told at once. Where the store delivers its events on the saving thread
     * (memory, MongoDB), telling one runs the workers of that process's next steps too, and those may take their time.
     */
    private static final int REPORT_THREADS = 4;

    /** Records outcomes the store could not take when they happened; daemons, started as there are any. */
    private final java.util.concurrent.ScheduledThreadPoolExecutor reports = lateReports();

    private static java.util.concurrent.ScheduledThreadPoolExecutor lateReports() {
        var threadNumber = new AtomicInteger();
        var scheduler = new java.util.concurrent.ScheduledThreadPoolExecutor(REPORT_THREADS, runnable -> {
            var thread = new Thread(runnable, "embedded-worker-reports-" + threadNumber.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setKeepAliveTime(1, TimeUnit.MINUTES);
        scheduler.allowCoreThreadTimeOut(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return scheduler;
    }

    /** An outcome to be told at {@code due}, in nanoseconds. */
    private record Late(long due, long sequence, Runnable report) implements Comparable<Late> {
        @Override
        public int compareTo(Late other) {
            var byTime = Long.compare(due - other.due, 0);
            return byTime != 0 ? byTime : Long.compare(sequence, other.sequence);
        }
    }

    /** The late outcomes of a process, next first, and whether a thread is telling one. */
    private static final class Turn {
        private final java.util.PriorityQueue<Late> waiting = new java.util.PriorityQueue<>();
        private boolean taken;
    }

    private final java.util.Map<String, Turn> turns = new java.util.HashMap<>();

    /** Tells it later, after the ones of the same process that are due before it and never beside them. */
    private void reportLater(String processId, Runnable report, long delayMillis) {
        var late = new Late(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMillis), sequence.getAndIncrement(), report);
        synchronized (turns) {
            turns.computeIfAbsent(processId, id -> new Turn()).waiting.add(late);
        }
        reports.schedule(() -> reportDue(processId), delayMillis, TimeUnit.MILLISECONDS);
    }

    /** Tells what is due of a process, unless a thread is at it: that one goes on with whatever fell due meanwhile. */
    private void reportDue(String processId) {
        while (true) {
            Late next;
            synchronized (turns) {
                var turn = turns.get(processId);
                if (turn == null || turn.taken) {
                    return;
                }
                if (turn.waiting.isEmpty()) {
                    turns.remove(processId);
                    return;
                }
                if (turn.waiting.peek().due - System.nanoTime() > 0) {
                    return; // its own moment comes
                }
                next = turn.waiting.poll();
                turn.taken = true;
            }
            try {
                next.report.run();
            } finally {
                synchronized (turns) {
                    turns.get(processId).taken = false;
                }
            }
        }
    }

    private void report(Waiting task, UpdateStepExecutionCommand outcome, long retryInMillis) {
        untold.remove(task);
        try {
            updateStepExecution.handle(outcome);
            task.over(true);
        } catch (Throwable reportingFailure) {
            if (EventFailures.isRetryable(reportingFailure) && !reports.isShutdown()) {
                // Usually the very reason the worker failed: the database is away, and its answer could not be
                // stored. Nobody else knows how the task ended, so it is told again until the store takes it.
                observe(reportingFailure);
                log.warn("Could not record the outcome of step execution {} yet; trying again in {}ms",
                        outcome.stepId(), retryInMillis, reportingFailure);
                try {
                    untold.add(task);
                    reportLater(String.valueOf(task.request().processId()), () -> {
                        if (untold.contains(task)) { // not once this node stops: its event is delivered to another
                            report(task, outcome, Math.min(retryInMillis * 2, MAX_REPORT_DELAY_MS));
                        }
                    }, retryInMillis);
                    return;
                } catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
                    untold.remove(task);
                }
            }
            if (task.delivery() != null && (reports.isShutdown() || EventFailures.isRetryable(reportingFailure))) {
                log.warn("This node stops before the outcome of step execution {} could be recorded; its task will be "
                        + "delivered again", outcome.stepId(), reportingFailure);
                task.over(false);
                return;
            }
            // Best effort by construction: if this cannot be written the step keeps waiting, and
            // only its timeout will free it. Said out loud rather than swallowed. Throwable, because
            // an Error escaping here would surface in whatever called the dispatch — the worker of
            // another step, when that step's answer is what dispatched this one.
            log.error("Could not record the outcome of step execution {}; it stays in flight until "
                    + "its timeout", outcome.stepId(), reportingFailure);
            task.over(true);
        }
    }

    /**
     * What goes in the process log, and therefore what an operator reads in the Errors tab and on
     * the graph's hover card. The root cause is included because the outer exception is often the
     * one that says least: {@code ResourceAccessException: I/O error on POST …: null} is a
     * {@code ConnectException} with the useful half removed.
     */
    private String describe(Throwable failure) {
        var message = new StringBuilder("Worker threw ").append(failure.getClass().getSimpleName());
        if (failure.getMessage() != null && !failure.getMessage().isBlank()) {
            message.append(": ").append(failure.getMessage());
        }
        var root = rootCauseOf(failure);
        if (root != failure) {
            message.append(" (caused by ").append(root.getClass().getSimpleName());
            if (root.getMessage() != null && !root.getMessage().isBlank()) {
                message.append(": ").append(root.getMessage());
            }
            message.append(')');
        }
        return message.toString();
    }

    /** Bounded, because a cause chain can be circular and this runs on a failure path. */
    private Throwable rootCauseOf(Throwable failure) {
        var cause = failure;
        for (int depth = 0; depth < 20 && cause.getCause() != null && cause.getCause() != cause; depth++) {
            cause = cause.getCause();
        }
        return cause;
    }
}
