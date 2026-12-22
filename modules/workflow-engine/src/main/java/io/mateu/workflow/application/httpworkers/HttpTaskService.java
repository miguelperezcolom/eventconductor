package io.mateu.workflow.application.httpworkers;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.out.UpstreamEventPublisher;
import io.mateu.workflow.application.services.RefusedWorkerReply;
import io.mateu.workflow.application.services.UpstreamInputGuard;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.StepsInjected;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskResourceCreated;
import io.mateu.workflow.input.TaskReportLimits;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.worker.FailureMarkers;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static io.mateu.workflow.application.httpworkers.HttpTaskException.Reason.CANCELLED;
import static io.mateu.workflow.application.httpworkers.HttpTaskException.Reason.INVALID;
import static io.mateu.workflow.application.httpworkers.HttpTaskException.Reason.LEASE_LOST;
import static io.mateu.workflow.application.httpworkers.HttpTaskException.Reason.NOT_FOUND;
import static io.mateu.workflow.application.httpworkers.HttpTaskException.Reason.REJECTED;
import static io.mateu.workflow.application.httpworkers.HttpTaskException.Reason.STALE_ATTEMPT;
import static io.mateu.workflow.application.httpworkers.HttpTaskException.Reason.UNAVAILABLE;

/**
 * The worker side of the HTTP queue: leasing tasks, and turning a worker's answer into the very
 * events a Kafka worker sends on {@code upstream} — {@link TaskStatusChanged}, {@link TaskLogEmitted}
 * for a failure's reason, {@link StepsInjected} for a DYNAMIC step — published through the engine's
 * own {@link UpstreamEventPublisher}. The engine cannot tell an HTTP worker from a Kafka one, and in
 * kafka mode the reply is keyed by process, so it reaches the node that owns the process whichever
 * node the worker called.
 *
 * <p><b>Whose replies.</b> A reply must present the {@code leaseToken} the task was handed over with (2.55):
 * a task's id is the step execution's, shown by the process API, so it says nothing about who is answering.
 * One with another token — the lease expired and the task went to another worker, or the caller never had
 * it — is refused with {@link HttpTaskException.Reason#LEASE_LOST}, and logged.
 *
 * <p><b>Late replies.</b> A reply must echo the {@code attempt} it was handed. One for a dispatch the
 * engine has replaced (the step was retried, the process restarted) is refused with
 * {@link HttpTaskException.Reason#STALE_ATTEMPT} and never reaches the engine. Within one dispatch the
 * holder's reply removes the task; the same reply sent again finds it gone, and changes nothing.
 *
 * <p><b>Time.</b> Leases run on {@code clock} — the wall clock (UTC) in production — and not on
 * {@code EngineClock}: like the outbox's delivery claims and leases, which {@code EngineClock} names
 * as not business time, a lease measures a worker thread and a socket waiting in real time. Skipping
 * business time in a test must not expire every lease a live worker holds, and a lease never feeds a
 * process or step timestamp. The {@code deadline} a worker is handed is therefore an instant, not
 * engine time.
 *
 * <p><b>Order.</b> The reply is published first and the task removed after, so a reply the engine
 * could not take right now leaves the task where it was (503, the worker retries) rather than lost.
 *
 * <p><b>A reply that can never be taken.</b> What a reply carries is checked here, against the limits the
 * engine applies to everything from outside ({@link UpstreamInputGuard}), before it travels. A completion over
 * them is not answered "retry": it would be refused the same way every time, the worker would give up, the
 * lease would expire and the handler would run again — for ever. The engine fails the task itself, with the
 * refusal as the reason ({@link RefusedWorkerReply}), removes it and answers
 * {@link HttpTaskException.Reason#REJECTED} — so a worker in any language, over any transport, is covered. A
 * failure's reason is cut to fit instead: the failure is what matters. A mid-task report over the limits is
 * refused {@link HttpTaskException.Reason#INVALID} and the task goes on.
 *
 * <p><b>A task nobody answers.</b> Every lease counts as a delivery. With {@link #maxDeliveries(int)} set, a
 * task that would be handed out once more than that — each worker that took it crashed, lost the engine or
 * could not report — is failed instead of delivered, with a reason that says so, rather than redelivered
 * without end.
 *
 * <p><b>Activation is RUNNING (2.49).</b> Leasing a task reports it {@link TaskStatus#RUNNING} for the
 * worker that took it — the very {@link TaskStatusChanged} a Kafka worker sends when it starts, with
 * the dispatch's {@code attempt} and the {@code workerId}, so the console shows the step running and
 * on whom. A redelivery (a lease that expired, or was given back, and was taken again) first logs
 * {@code "Task redelivered to worker … (delivery n)"} on the step, then reports RUNNING for the new
 * holder. A lease that expires does not take the step back to PENDING: nothing watches for the
 * moment it expires (the task simply becomes claimable again), and PENDING/RUNNING are the same to
 * every rule that decides anything — timeouts count from the step's start, the stalled-step report
 * and cancellation take both — so the step stays RUNNING, naming its last holder, until a worker
 * takes it again or the step ends. The reports go through the engine's own path, so an attempt the
 * engine has replaced, or a step that already ended (the worker answered first), drops them there.
 * They are sent off the dispatcher thread ({@code reports}): an activation never waits on the engine,
 * and a report the engine could not take is logged and lost — it is visibility, never the outcome.
 */
@Slf4j
public class HttpTaskService implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpTaskQueue queue;
    private final UpstreamEventPublisher upstream;
    private final HttpWorkerMetrics metrics;
    private final Clock clock;
    private final Executor reports;
    /** Told the id of every task this node removed from the queue on a worker's answer (2.50, the SSE streams). */
    private volatile java.util.function.Consumer<String> answered = id -> { };

    /** Reports activations on the calling thread: for tests and hand-built services. */
    public HttpTaskService(HttpTaskQueue queue, UpstreamEventPublisher upstream, HttpWorkerMetrics metrics,
                           Clock clock) {
        this(queue, upstream, metrics, clock, Runnable::run);
    }

    /**
     * @param reports where activations are reported to the engine (RUNNING); production passes
     *                {@link #reportExecutor()}, so the long-poll dispatcher never waits on the engine
     */
    public HttpTaskService(HttpTaskQueue queue, UpstreamEventPublisher upstream, HttpWorkerMetrics metrics,
                           Clock clock, Executor reports) {
        this.queue = queue;
        this.upstream = upstream;
        this.metrics = metrics;
        this.clock = clock;
        this.reports = reports;
    }

    /**
     * One daemon thread, so reports reach the engine in the order the leases were taken (a
     * redelivery's after the first delivery's), with a bounded backlog: past it a report is dropped
     * and logged — the step then shows PENDING until the worker answers, as before 2.49.
     */
    public static ExecutorService reportExecutor() {
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(10_000),
                runnable -> {
                    var thread = new Thread(runnable, "http-workers-activation-reports");
                    thread.setDaemon(true);
                    return thread;
                },
                (runnable, pool) -> {
                    if (!pool.isShutdown()) {
                        log.warn("Too many HTTP worker activations waiting to be reported; one is dropped "
                                + "(its step shows PENDING until the worker answers)");
                    }
                });
        return executor;
    }

    /** Stops the report thread, if this service owns one; pending reports are given a moment to go out. */
    @Override
    public void close() {
        if (reports instanceof ExecutorService executor) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Who to tell when a task is answered on this node — completed, failed, or its cancellation heard —
     * so a task stream (SSE, 2.50) frees the slot at once. Replies on other nodes are not seen here: the
     * streams check the queue for those.
     */
    public void onAnswered(java.util.function.Consumer<String> listener) {
        this.answered = listener == null ? id -> { } : listener;
    }

    private void answered(String id) {
        try {
            answered.accept(id);
        } catch (RuntimeException e) {
            log.debug("Answer listener failed for task {}", id, e);
        }
    }

    /** Finds who a process runs for, to hand a leased task over with it; null: tasks go without. */
    private java.util.function.Function<String, io.mateu.workflow.security.Initiator> initiators;

    public void initiators(java.util.function.Function<String, io.mateu.workflow.security.Initiator> initiators) {
        this.initiators = initiators;
    }

    /** Signs a leased task for its worker (TaskAssertions: initiator token, assertion); null: tasks go unsigned. */
    private java.util.function.UnaryOperator<HttpTask> assertions;

    public void assertions(java.util.function.UnaryOperator<HttpTask> assertions) {
        this.assertions = assertions;
    }

    /** Whether a reply that presents no lease token is taken, as before 2.55. */
    private volatile boolean acceptUnboundReplies;

    /**
     * Takes replies that present no lease token ({@code workflow.workers.accept-unbound-replies}), while workers
     * older than 2.55 are being upgraded. One that presents a wrong token is refused either way.
     */
    public void acceptUnboundReplies(boolean accept) {
        this.acceptUnboundReplies = accept;
    }

    /** The most leases one dispatch of a task is given before it is failed; 0 or less: no limit. */
    private volatile int maxDeliveries;

    /**
     * How many times one dispatch of a task may be leased ({@code workflow.workers.http.max-deliveries}). A
     * task claimed once more than that is failed, finally, instead of handed out. 0 or less: no limit.
     */
    public void maxDeliveries(int maxDeliveries) {
        this.maxDeliveries = maxDeliveries;
    }

    /** The lease clock's now (wall clock, UTC in production). */
    public LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    /** Leases up to {@code max} tasks of {@code topics} to {@code workerId} for {@code lease}. */
    public List<HttpTask> claim(String workerId, Collection<String> topics, int max, Duration lease) {
        if (topics == null || topics.isEmpty() || max <= 0) {
            return List.of();
        }
        var now = now();
        var tasks = deliverable(queue.claim(topics, max, workerId, now, now.plus(lease)));
        if (initiators != null && !tasks.isEmpty()) {
            tasks = tasks.stream().map(task -> task.processId() == null ? task
                    : task.withInitiator(initiators.apply(task.processId()))).toList();
        }
        if (assertions != null && !tasks.isEmpty()) {
            tasks = tasks.stream().map(assertions).toList();
        }
        for (var task : tasks) {
            metrics.activated(task.topic(), task.deliveries() > 1);
            if (task.deliveries() > 1) {
                log.info("Task {} (step '{}' of process {}) redelivered to worker {}: delivery {}",
                        task.id(), task.stepId(), task.processId(), workerId, task.deliveries());
            }
        }
        reportActivated(workerId, tasks);
        return tasks;
    }

    /** The claimed tasks that may still be handed out; one past {@link #maxDeliveries} is failed instead. */
    private List<HttpTask> deliverable(List<HttpTask> claimed) {
        var limit = maxDeliveries;
        if (limit <= 0 || claimed.stream().noneMatch(task -> task.deliveries() > limit)) {
            return claimed;
        }
        var kept = new ArrayList<HttpTask>(claimed.size());
        for (var task : claimed) {
            if (task.deliveries() <= limit) {
                kept.add(task);
            } else {
                failUndelivered(task, limit);
            }
        }
        return kept;
    }

    private void failUndelivered(HttpTask task, int limit) {
        var reason = "TASK_DELIVERY_LIMIT: the task was delivered to a worker " + limit + " times and never "
                + "answered (the last one: " + task.workerId() + "). Every worker that took it stopped before "
                + "reporting a result — it crashed, lost the engine, or could not send its answer — so the task is "
                + "failed instead of being delivered again (workflow.workers.http.max-deliveries=" + limit + ")";
        try {
            publish(new TaskLogEmitted(task.id(), MessageType.Error, FailureMarkers.nonRetryable(reason)));
            publish(new TaskStatusChanged(task.id(), TaskStatus.ERROR, List.of(), task.processId(), true,
                    task.attempt()));
            queue.remove(task.id(), task.attempt());
            forgetCounts(task);
            metrics.reply("undelivered");
            answered(task.id());
            log.warn("Task {} (step '{}' of process {}) failed after {} deliveries without an answer",
                    task.id(), task.stepId(), task.processId(), limit);
        } catch (RuntimeException e) {
            // The engine did not take the failure: the task is given back and failed on a later claim.
            log.warn("Could not fail task {} past its delivery limit; it is tried again: {}", task.id(), e.toString());
            release(List.of(task));
        }
    }

    /**
     * Tells the engine the tasks are being worked on, by whom (see the class comment). Before the
     * tasks are handed over, so a report is always published ahead of the worker's answer; the engine
     * drops one that arrives after it anyway.
     */
    private void reportActivated(String workerId, List<HttpTask> tasks) {
        for (var task : tasks) {
            if (io.mateu.workflow.application.detached.DetachedTasks.isDetached(task.id())) {
                continue; // not a step's: there is no step to show running
            }
            try {
                reports.execute(() -> report(workerId, task));
            } catch (RuntimeException e) {
                log.warn("Could not report task {} running on worker {}: {}", task.id(), workerId, e.toString());
            }
        }
    }

    private void report(String workerId, HttpTask task) {
        try {
            if (task.deliveries() > 1) {
                upstream.publish(new TaskLogEmitted(task.id(), MessageType.Info, redeliveredLine(workerId, task)));
            }
            upstream.publish(TaskStatusChanged.running(task.id(), task.processId(), task.attempt(), workerId));
        } catch (RuntimeException e) {
            log.warn("The engine did not take the RUNNING report of task {} (worker {}): {}", task.id(), workerId,
                    e.toString());
        }
    }

    static String redeliveredLine(String workerId, HttpTask task) {
        return "Task redelivered to worker " + workerId + " (delivery " + task.deliveries()
                + "): the previous lease expired, or was given back, without an answer";
    }

    /** Gives back leases an activation could not hand to anybody. */
    public void release(List<HttpTask> tasks) {
        for (var task : tasks) {
            try {
                queue.release(task.id(), task.leaseToken());
            } catch (RuntimeException e) {
                log.warn("Could not give back the lease of task {}; it is redelivered when it expires", task.id(), e);
            }
        }
    }

    /**
     * A worker gives back a task it will not run (it is stopping): the lease ends now, not when it expires, and
     * the next worker that asks gets it. A lease token that is no longer the task's changes nothing.
     */
    public void release(String id, String leaseToken) {
        queue.release(id, leaseToken);
    }

    /**
     * The worker finished the task: its output variables go to the engine. An output the engine does not accept
     * (over its input limits) fails the task instead, and the call is refused
     * {@link HttpTaskException.Reason#REJECTED} — see the class comment.
     */
    public void complete(String id, String leaseToken, Integer attempt, Map<String, Object> variables) {
        var task = answerable(id, leaseToken, attempt);
        try {
            publish(new TaskStatusChanged(task.id(), TaskStatus.COMPLETED, toVariables(variables), task.processId(),
                    false, task.attempt()));
        } catch (HttpTaskException e) {
            if (e.reason() != INVALID) {
                throw e;
            }
            throw rejected(task, e.getMessage());
        }
        queue.remove(task.id(), task.attempt());
        forgetCounts(task);
        metrics.reply("completed");
        answered(task.id());
    }

    /**
     * Fails the task whose completion is refused for what it carries, and says so to the worker: the same
     * completion would be refused on every delivery, so there is nothing to redeliver.
     */
    private HttpTaskException rejected(HttpTask task, String why) {
        var reason = FailureMarkers.nonRetryable(RefusedWorkerReply.reasonOf(why));
        publish(new TaskLogEmitted(task.id(), MessageType.Error, reason));
        publish(new TaskStatusChanged(task.id(), TaskStatus.ERROR, List.of(), task.processId(), true,
                task.attempt()));
        queue.remove(task.id(), task.attempt());
        forgetCounts(task);
        metrics.reply("rejected");
        answered(task.id());
        log.warn("The completion of task {} (step '{}' of process {}) was refused: {}. The task is failed.",
                task.id(), task.stepId(), task.processId(), why);
        return new HttpTaskException(REJECTED, "The completion of task " + task.id() + " is refused: " + why
                + ". The engine failed the task with this reason; it is not delivered again.");
    }

    /**
     * The worker failed the task. The reason ({@code code: message}) is logged on the process, cut to the
     * longest value the engine takes; a failure that is not {@code retryable} fails the step at once instead of
     * spending its retries.
     */
    public void fail(String id, String leaseToken, Integer attempt, String code, String message, boolean retryable) {
        var task = answerable(id, leaseToken, attempt);
        var reason = FailureMarkers.fitting(reasonOf(code, message));
        if (!retryable) {
            reason = FailureMarkers.nonRetryable(reason);
        }
        publish(new TaskLogEmitted(task.id(), MessageType.Error, reason));
        publish(new TaskStatusChanged(task.id(), TaskStatus.ERROR, List.of(), task.processId(), !retryable,
                task.attempt()));
        queue.remove(task.id(), task.attempt());
        forgetCounts(task);
        metrics.reply("failed");
        answered(task.id());
    }

    // -- reports while the task runs (2.50) ----------------------------------------------------------------

    /**
     * A log line about the task while it runs, recorded on its step like the engine's own lines. Validated like
     * {@link #complete} (an unknown task, a stale attempt, a cancelled task refuse it the same way); cut to
     * {@link TaskReportLimits#MAX_LOG_MESSAGE_LENGTH}; at most {@link TaskReportLimits#MAX_LOG_LINES_PER_TASK}
     * per attempt on this node.
     */
    public void log(String taskId, String leaseToken, Integer attempt, MessageType type, String message) {
        if (message == null || message.isBlank()) {
            throw new HttpTaskException(INVALID, "message is required");
        }
        var task = reportable(taskId, leaseToken, attempt);
        counted(task, ReportKind.LOG);
        publish(new TaskLogEmitted(task.id(), type == null ? MessageType.Info : type, TaskReportLimits.truncate(message)));
    }

    /**
     * A resource — a named link, an absolute http(s) URL — attached to the task's process, shown in its Resources
     * tab. Validated like {@link #complete}; at most {@link TaskReportLimits#MAX_RESOURCES_PER_TASK} per attempt.
     */
    public void resource(String taskId, String leaseToken, Integer attempt, String name, String url) {
        try {
            TaskReportLimits.checkResource(name, url);
        } catch (io.mateu.workflow.input.InputLimits.InputRejectedException e) {
            throw new HttpTaskException(INVALID, e.getMessage());
        }
        var task = reportable(taskId, leaseToken, attempt);
        counted(task, ReportKind.RESOURCE);
        publish(new TaskResourceCreated(task.id(), UUID.randomUUID().toString(), "link", name.strip(), url.strip()));
    }

    /**
     * Variables merged into the task's process now, while it runs: a {@link TaskStatus#RUNNING} report carrying
     * them, which the engine applies as it applies a completion's (not for a step with an output mapping: the
     * engine logs a warning instead). Values as {@link #complete} takes them. Validated like {@link #complete};
     * at most {@link TaskReportLimits#MAX_VARIABLE_UPDATES_PER_TASK} per attempt.
     */
    public void variables(String taskId, String leaseToken, Integer attempt, Map<String, Object> variables) {
        if (variables == null || variables.isEmpty()) {
            throw new HttpTaskException(INVALID, "variables is required: at least one");
        }
        var converted = toVariables(variables);
        try {
            io.mateu.workflow.input.InputLimits.checkVariables(converted, "a variable update");
        } catch (io.mateu.workflow.input.InputLimits.InputRejectedException e) {
            throw new HttpTaskException(INVALID, e.getMessage());
        }
        var task = reportable(taskId, leaseToken, attempt);
        counted(task, ReportKind.VARIABLES);
        publish(new TaskStatusChanged(task.id(), TaskStatus.RUNNING, converted, task.processId(), false,
                task.attempt()));
    }

    private enum ReportKind {
        LOG("log lines", TaskReportLimits.MAX_LOG_LINES_PER_TASK),
        RESOURCE("resources", TaskReportLimits.MAX_RESOURCES_PER_TASK),
        VARIABLES("variable updates", TaskReportLimits.MAX_VARIABLE_UPDATES_PER_TASK);

        final String what;
        final int limit;

        ReportKind(String what, int limit) {
            this.what = what;
            this.limit = limit;
        }
    }

    /** Most task attempts whose report counts this node keeps; the least recently reporting one is forgotten. */
    private static final int MAX_COUNTED_TASKS = 10_000;

    /** Reports per task attempt on this node (task id + attempt → counts by kind), bounded. */
    private final Map<String, int[]> reportCounts = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, int[]> eldest) {
                    return size() > MAX_COUNTED_TASKS;
                }
            });

    private void counted(HttpTask task, ReportKind kind) {
        var key = task.id() + "#" + task.attempt();
        synchronized (reportCounts) {
            var counts = reportCounts.computeIfAbsent(key, k -> new int[ReportKind.values().length]);
            if (counts[kind.ordinal()] >= kind.limit) {
                throw new HttpTaskException(INVALID, "Task " + task.id() + " reached the limit of " + kind.limit + " "
                        + kind.what + " per attempt.");
            }
            counts[kind.ordinal()]++;
        }
    }

    private void forgetCounts(HttpTask task) {
        reportCounts.remove(task.id() + "#" + task.attempt());
    }

    /**
     * Injects steps into the process of a DYNAMIC step's task; the task stays the worker's, to be
     * completed afterwards. The engine validates the batch and fails the step if it is refused.
     */
    public void inject(String id, String leaseToken, Integer attempt, String stepsJson) {
        if (stepsJson == null || stepsJson.isBlank()) {
            throw new HttpTaskException(INVALID, "steps is required");
        }
        var task = answerable(id, leaseToken, attempt);
        publish(new StepsInjected(task.id(), task.processId(), stepsJson, task.attempt()));
        metrics.reply("injected");
    }

    /**
     * Extends the lease, or says the task was cancelled (the row is then dropped: the worker knows).
     *
     * @param leaseToken the lease the worker was handed
     * @param extension  from now; capped by the caller
     */
    public Heartbeat heartbeat(String id, String leaseToken, Duration extension) {
        if (leaseToken == null || leaseToken.isBlank()) {
            throw new HttpTaskException(INVALID, "leaseToken is required");
        }
        var task = queue.find(id).orElseThrow(() -> gone(id));
        // Before the cancellation is told: hearing it removes the task, which is its holder's to hear.
        if (!sameToken(leaseToken, task.leaseToken())) {
            throw leaseLost(id);
        }
        if (task.cancelled()) {
            return cancelledHeartbeat(task);
        }
        var until = now().plus(extension);
        if (queue.extend(id, leaseToken, until)) {
            return new Heartbeat(false, until);
        }
        // Lost a race: cancelled or re-leased between the read and the update.
        var current = queue.find(id).orElseThrow(() -> gone(id));
        if (current.cancelled() && sameToken(leaseToken, current.leaseToken())) {
            return cancelledHeartbeat(current);
        }
        throw leaseLost(id);
    }

    private Heartbeat cancelledHeartbeat(HttpTask task) {
        queue.remove(task.id(), task.attempt());
        metrics.cancelled("delivered");
        answered(task.id());
        return new Heartbeat(true, null);
    }

    public record Heartbeat(boolean cancelled, LocalDateTime leaseUntil) {
    }

    /** The queued task a reply is for, if the reply is still wanted. */
    private HttpTask answerable(String id, String leaseToken, Integer attempt) {
        return answerable(id, leaseToken, attempt, true);
    }

    /** The queued task a mid-task report is for: {@link #answerable}'s checks, without counting a reply. */
    private HttpTask reportable(String id, String leaseToken, Integer attempt) {
        return answerable(id, leaseToken, attempt, false);
    }

    private HttpTask answerable(String id, String leaseToken, Integer attempt, boolean reply) {
        var task = queue.find(id).orElse(null);
        if (task == null) {
            if (reply) {
                metrics.reply("gone");
            }
            throw gone(id);
        }
        if (task.attempt() != null) {
            if (attempt == null) {
                throw new HttpTaskException(INVALID, "attempt is required: echo the attempt the task was activated with");
            }
            if (!Objects.equals(attempt, task.attempt())) {
                if (reply) {
                    metrics.reply("stale");
                }
                throw new HttpTaskException(STALE_ATTEMPT, "Task " + id + " is on attempt " + task.attempt()
                        + "; a reply for attempt " + attempt + " is no longer wanted.");
            }
        }
        checkHolder(task, leaseToken, reply);
        if (task.cancelled()) {
            queue.remove(task.id(), task.attempt());
            metrics.reply("cancelled");
            answered(task.id());
            throw new HttpTaskException(CANCELLED, "Task " + id + " was cancelled by the engine.");
        }
        return task;
    }

    /**
     * Refuses a reply that does not come from whoever holds the task: a task id is no secret (it is the step
     * execution's), the lease token is. A lease that expired and that nobody has taken since is still its
     * holder's: the work was done, and refusing it would only have it done again.
     */
    private void checkHolder(HttpTask task, String leaseToken, boolean reply) {
        if (leaseToken == null || leaseToken.isBlank()) {
            if (acceptUnboundReplies) {
                return;
            }
            log.warn("Refused a reply without a lease token for task {} (step '{}' of process {})", task.id(),
                    task.stepId(), task.processId());
            if (reply) {
                metrics.reply("unbound");
            }
            throw new HttpTaskException(INVALID, "leaseToken is required: echo the leaseToken the task was activated "
                    + "with. Workers older than 2.55 do not send it: upgrade them, or set "
                    + "workflow.workers.accept-unbound-replies=true on the engine meanwhile.");
        }
        if (!sameToken(leaseToken, task.leaseToken())) {
            log.warn("Refused a reply for task {} (step '{}' of process {}) from a worker that does not hold its"
                            + " lease; the holder is {}", task.id(), task.stepId(), task.processId(), task.workerId());
            if (reply) {
                metrics.reply("lease-lost");
            }
            throw leaseLost(task.id());
        }
    }

    private static boolean sameToken(String presented, String current) {
        return current != null && java.security.MessageDigest.isEqual(
                presented.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                current.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static HttpTaskException leaseLost(String id) {
        return new HttpTaskException(LEASE_LOST, "The lease of task " + id + " is not yours: it expired and the task "
                + "was given to another worker, or the lease token is wrong.");
    }

    private void publish(io.mateu.workflow.ddd.DomainEvent event) {
        try {
            // Checked here, before it travels: in kafka mode the reply goes to a topic and nobody would tell
            // the worker; embedded, the engine's own check is this one.
            UpstreamInputGuard.check(event);
            upstream.publish(event);
        } catch (io.mateu.workflow.input.InputLimits.InputRejectedException e) {
            // Not "retry": the same reply is refused the same way every time.
            throw new HttpTaskException(INVALID, e.getMessage(), e);
        } catch (RuntimeException e) {
            log.warn("The engine did not take a worker reply ({}): {}", event.getClass().getSimpleName(), e.toString());
            throw new HttpTaskException(UNAVAILABLE, "The engine could not take the reply right now; retry it.", e);
        }
    }

    private static HttpTaskException gone(String id) {
        return new HttpTaskException(NOT_FOUND, "No task " + id + " is waiting for a reply: it was answered already, "
                + "cancelled, or never served over HTTP.");
    }

    static String reasonOf(String code, String message) {
        var hasCode = code != null && !code.isBlank();
        var hasMessage = message != null && !message.isBlank();
        if (hasCode && hasMessage && !message.equals(code)) {
            return code + ": " + message;
        }
        if (hasCode) {
            return code;
        }
        return hasMessage ? message : "The worker reported a failure without a reason";
    }

    /** Worker variables in: strings as they are, anything else as its JSON text — as a Java worker's output. */
    static List<Variable> toVariables(Map<String, Object> variables) {
        if (variables == null) {
            return List.of();
        }
        var result = new ArrayList<Variable>(variables.size());
        variables.forEach((name, value) -> result.add(new Variable(name, stringify(value))));
        return result;
    }

    private static String stringify(Object value) {
        if (value == null || value instanceof String) {
            return (String) value;
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new HttpTaskException(INVALID, "Unreadable variable value: " + e.getMessage());
        }
    }

    /** A fresh, unguessable lease token. */
    public static String newLeaseToken() {
        return UUID.randomUUID().toString();
    }
}
