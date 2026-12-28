package io.mateu.workflow.grpcworkers;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.mateu.workflow.application.httpworkers.HttpTask;
import io.mateu.workflow.application.httpworkers.HttpTaskException;
import io.mateu.workflow.application.httpworkers.HttpTaskService;
import io.mateu.workflow.application.httpworkers.HttpTaskWaiters;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.worker.grpc.Ack;
import io.mateu.workflow.worker.grpc.Cancelled;
import io.mateu.workflow.worker.grpc.EngineMessage;
import io.mateu.workflow.worker.grpc.Hello;
import io.mateu.workflow.worker.grpc.Task;
import io.mateu.workflow.worker.grpc.WorkerMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * One worker's stream: what {@code /activate} and the reply endpoints do for an HTTP worker, on one
 * connection.
 *
 * <p><b>Leasing.</b> After the worker's {@code Hello} the session keeps one activation waiting in
 * {@link HttpTaskWaiters} — the long-poll's own dispatcher, so the claim, lease, lease token, attempt,
 * redelivery and RUNNING report are exactly an HTTP activation's, and so are its fairness and wake-ups —
 * asking for as many tasks as the worker has credit for: {@code max_tasks} minus the tasks this stream holds
 * leased and unanswered. The tasks it gets are pushed at once. A held task frees its credit when the worker
 * completes or fails it, when the engine refuses a reply or heartbeat for it as gone (answered, stale,
 * cancelled, lease lost), or when its lease runs out without a heartbeat (the task is then the queue's again,
 * and any worker may get it). With no credit left nothing is asked for: leased tasks never pile up behind a
 * slow worker.
 *
 * <p><b>End.</b> When the stream ends — the worker hangs up, the network drops, the engine stops — the waiting
 * activation is withdrawn (tasks the dispatcher hands it afterwards are given back at once) and nothing is
 * reported for the tasks the worker holds: their leases expire and they are redelivered, at least once.
 *
 * <p><b>A worker that stops</b> says so ({@code Stopping}) and is given nothing more; what it had not started it
 * gives back ({@code Release}), and its stream stays open for the answers of the tasks it runs.
 *
 * <p><b>A worker that may be gone.</b> A lease that runs out with nothing heard from the worker since it was given
 * may mean the connection is lost and nobody has noticed yet. Nothing more is pushed until the worker says
 * something, or {@code silence} has passed: by then the connection's keepalive has ended the stream of a lost one.
 *
 * <p><b>Reports.</b> Log lines, resources and variable updates go to {@code HttpTaskService.log / resource /
 * variables}, validated and bounded as over HTTP; each is acknowledged or refused like a reply, and none of them
 * ends the task or frees its credit.
 *
 * <p>Thread-safety: gRPC calls {@link #onNext} serially; activations complete on the dispatcher thread and
 * the ticker calls {@link #tick}. State is guarded by {@code this}, writes to the stream by {@code out}, and
 * no engine call is made while holding either.
 */
final class WorkerSession implements StreamObserver<WorkerMessage> {

    private static final Logger log = LoggerFactory.getLogger(WorkerSession.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };
    private static final int MAX_ID_LENGTH = 255;
    private static final Duration MIN_LEASE = Duration.ofSeconds(1);

    private final ServerCallStreamObserver<EngineMessage> out;
    private final HttpTaskService service;
    private final HttpTaskWaiters waiters;
    private final HttpWorkersProperties properties;
    private final String credential;
    private final Consumer<WorkerSession> onEnd;

    /** The tasks this stream holds leased and unanswered, by id. */
    private final Map<String, Held> held = new LinkedHashMap<>();

    /** A task pushed to this stream: the attempt and lease token it was pushed with, and its lease expiry (the service's clock). */
    private record Held(Integer attempt, String leaseToken, LocalDateTime until, long givenAt) {
    }
    private final Duration silence;
    /** {@link System#nanoTime()} of the worker's last message. */
    private long lastHeard = System.nanoTime();
    /** When a lease ran out in silence, until the worker is heard again; null otherwise. */
    private Long doubtSince;
    private boolean stopping;
    private String workerId;
    private Set<String> topics;
    private int maxTasks;
    private Duration lease;
    private CompletableFuture<List<HttpTask>> pending;
    private boolean ended;

    WorkerSession(ServerCallStreamObserver<EngineMessage> out, HttpTaskService service, HttpTaskWaiters waiters,
                  HttpWorkersProperties properties, String credential, Duration silence,
                  Consumer<WorkerSession> onEnd) {
        this.out = out;
        this.service = service;
        this.waiters = waiters;
        this.properties = properties;
        this.credential = credential;
        this.silence = silence;
        this.onEnd = onEnd;
    }

    // -- the worker's messages ---------------------------------------------------------------------------

    @Override
    public void onNext(WorkerMessage message) {
        boolean back;
        synchronized (this) {
            lastHeard = System.nanoTime();
            back = doubtSince != null;
            doubtSince = null;
        }
        handle(message);
        if (back) {
            arm();
        }
    }

    private void handle(WorkerMessage message) {
        var kind = message.getKindCase();
        if (kind == WorkerMessage.KindCase.HELLO) {
            hello(message.getRequestId(), message.getHello());
            return;
        }
        if (!greeted()) {
            close(Status.FAILED_PRECONDITION.withDescription("The first message of a worker stream must be Hello"));
            return;
        }
        var id = message.getRequestId();
        switch (kind) {
            case COMPLETE -> {
                var m = message.getComplete();
                answer(id, "complete", m.getTaskId(), m.hasAttempt() ? m.getAttempt() : null, true, () -> {
                    service.complete(m.getTaskId(), leaseOf(m.getTaskId(), m.getLeaseToken()), m.hasAttempt() ? m.getAttempt() : null, variables(m.getVariablesJson()));
                    return null;
                });
            }
            case FAIL -> {
                var m = message.getFail();
                answer(id, "fail", m.getTaskId(), m.hasAttempt() ? m.getAttempt() : null, true, () -> {
                    service.fail(m.getTaskId(), leaseOf(m.getTaskId(), m.getLeaseToken()), m.hasAttempt() ? m.getAttempt() : null, m.getCode(), m.getMessage(),
                            m.getRetryable());
                    return null;
                });
            }
            case HEARTBEAT -> heartbeat(id, message.getHeartbeat());
            case LOG -> {
                var m = message.getLog();
                answer(id, "log", m.getTaskId(), null, false, () -> {
                    var type = switch (m.getLevel()) {
                        case ERROR -> MessageType.Error;
                        case WARNING -> MessageType.Warning;
                        default -> MessageType.Info;
                    };
                    service.log(m.getTaskId(), leaseOf(m.getTaskId(), m.getLeaseToken()), m.hasAttempt() ? m.getAttempt() : null, type, m.getMessage());
                    return null;
                });
            }
            case RESOURCE -> {
                var m = message.getResource();
                answer(id, "resource", m.getTaskId(), null, false, () -> {
                    service.resource(m.getTaskId(), leaseOf(m.getTaskId(), m.getLeaseToken()), m.hasAttempt() ? m.getAttempt() : null, m.getName(), m.getUrl());
                    return null;
                });
            }
            case VARIABLES -> {
                var m = message.getVariables();
                answer(id, "variables", m.getTaskId(), null, false, () -> {
                    service.variables(m.getTaskId(), leaseOf(m.getTaskId(), m.getLeaseToken()), m.hasAttempt() ? m.getAttempt() : null,
                            variables(m.getVariablesJson()));
                    return null;
                });
            }
            case STOPPING -> {
                stopGiving();
                send(EngineMessage.newBuilder().setAck(Ack.newBuilder().setKind("stopping").setRequestId(id)).build());
            }
            case RELEASE -> {
                var m = message.getRelease();
                answer(id, "release", m.getTaskId(), null, true, () -> {
                    var token = leaseOf(m.getTaskId(), m.getLeaseToken());
                    if (token == null) {
                        throw new HttpTaskException(HttpTaskException.Reason.INVALID, "lease_token is required");
                    }
                    waiters.giveBack(m.getTaskId(), token);
                    return null;
                });
            }
            default -> send(error(id, "", "unknown", "INVALID", "Empty or unknown message"));
        }
    }

    @Override
    public void onError(Throwable t) {
        log.debug("Worker stream of {} ended: {}", workerId, t.toString());
        end();
    }

    @Override
    public void onCompleted() {
        end();
        synchronized (out) {
            try {
                out.onCompleted();
            } catch (RuntimeException e) {
                log.debug("Could not close the worker stream of {}: {}", workerId, e.toString());
            }
        }
    }

    private void hello(long requestId, Hello hello) {
        if (greeted()) {
            send(error(requestId, "", "hello", "INVALID", "Hello was already sent on this stream"));
            return;
        }
        var id = hello.getWorkerId().trim();
        if (id.isEmpty() || id.length() > MAX_ID_LENGTH) {
            close(Status.INVALID_ARGUMENT.withDescription("worker_id is required (at most " + MAX_ID_LENGTH + " characters)"));
            return;
        }
        var wanted = new LinkedHashSet<String>();
        hello.getTopicsList().stream().filter(t -> t != null && !t.isBlank()).map(String::trim).forEach(wanted::add);
        if (wanted.isEmpty()) {
            close(Status.INVALID_ARGUMENT.withDescription("topics is required: the step topics this worker serves"));
            return;
        }
        synchronized (this) {
            workerId = id;
            topics = Set.copyOf(wanted);
            maxTasks = Math.max(1, Math.min(Math.max(1, properties.getMaxTasks()), hello.getMaxTasks()));
            lease = leaseOf(hello.getLeaseMs());
        }
        log.info("Worker {} connected over gRPC (credential '{}'): topics {}, up to {} task(s) at once, lease {}",
                id, credential, wanted, maxTasks, lease);
        send(EngineMessage.newBuilder().setAck(Ack.newBuilder().setKind("hello").setRequestId(requestId)).build());
        arm();
    }

    private void heartbeat(long requestId, io.mateu.workflow.worker.grpc.Heartbeat beat) {
        var taskId = beat.getTaskId();
        try {
            var result = service.heartbeat(taskId, beat.getLeaseToken(), leaseOf(beat.getExtendMs()));
            if (result.cancelled()) {
                forget(taskId);
                send(EngineMessage.newBuilder().setCancelled(Cancelled.newBuilder().setTaskId(taskId)
                        .setRequestId(requestId)).build());
            } else {
                synchronized (this) {
                    held.computeIfPresent(taskId, (k, h) -> new Held(h.attempt(), h.leaseToken(), result.leaseUntil(), System.nanoTime()));
                }
                send(EngineMessage.newBuilder().setAck(Ack.newBuilder().setTaskId(taskId).setKind("heartbeat")
                        .setRequestId(requestId).setDeadline(instant(result.leaseUntil()))).build());
            }
        } catch (HttpTaskException e) {
            if (e.reason() != HttpTaskException.Reason.INVALID && e.reason() != HttpTaskException.Reason.UNAVAILABLE) {
                forget(taskId);
            }
            send(error(requestId, taskId, "heartbeat", e.reason().name(), e.getMessage()));
        } catch (RuntimeException e) {
            log.warn("Heartbeat of task {} from worker {} failed", taskId, workerId, e);
            send(error(requestId, taskId, "heartbeat", "INTERNAL", e.toString()));
        }
        arm();
    }

    @FunctionalInterface
    private interface Call {
        String run();
    }

    /**
     * Runs a reply and answers it. {@code ends}: a completion or failure, which frees the task's credit when
     * taken — or when refused because the task is no longer this worker's.
     */
    private void answer(long requestId, String kind, String taskId, Integer attempt, boolean ends, Call call) {
        try {
            call.run();
            if (ends) {
                forget(taskId);
            }
            send(EngineMessage.newBuilder().setAck(Ack.newBuilder().setTaskId(taskId).setKind(kind)
                    .setRequestId(requestId)).build());
        } catch (HttpTaskException e) {
            if (ends && gone(e.reason()) && !staleReply(e.reason(), taskId, attempt)) {
                forget(taskId);
            }
            send(error(requestId, taskId, kind, e.reason().name(), e.getMessage()));
        } catch (RuntimeException e) {
            log.warn("The {} of task {} from worker {} failed", kind, taskId, workerId, e);
            send(error(requestId, taskId, kind, "INTERNAL", e.toString()));
        }
        if (ends) {
            arm();
        }
    }

    /**
     * A STALE_ATTEMPT for an attempt other than the one pushed here is about the reply (a worker echoing the
     * wrong attempt), not about the task this stream holds: its credit stays taken until a proper reply or
     * the lease's end.
     */
    private synchronized boolean staleReply(HttpTaskException.Reason reason, String taskId, Integer attempt) {
        var mine = held.get(taskId);
        return reason == HttpTaskException.Reason.STALE_ATTEMPT && mine != null
                && !java.util.Objects.equals(mine.attempt(), attempt);
    }

    /**
     * The lease a message comes from: the one it names, or — a worker older than 2.55 names none — the one of the
     * task this very stream holds. Null when it names none and the stream does not hold the task.
     */
    private synchronized String leaseOf(String taskId, String named) {
        if (named != null && !named.isBlank()) {
            return named;
        }
        var mine = held.get(taskId);
        return mine == null ? null : mine.leaseToken();
    }

    private static boolean gone(HttpTaskException.Reason reason) {
        return switch (reason) {
            // REJECTED: the engine failed the task over a completion it will never accept — it is gone too.
            case NOT_FOUND, STALE_ATTEMPT, LEASE_LOST, CANCELLED, REJECTED -> true;
            default -> false;
        };
    }

    // -- leasing -----------------------------------------------------------------------------------------

    /** The periodic look: leases that ran out free their credit, and a refused activation is tried again. */
    void tick() {
        arm();
    }

    /** Asks for as many tasks as the worker has credit for, unless an activation is already waiting. */
    private void arm() {
        CompletableFuture<List<HttpTask>> future;
        CompletableFuture<List<HttpTask>> withdrawn = null;
        synchronized (this) {
            if (ended || stopping || workerId == null) {
                return;
            }
            if (mayBeGone()) {
                withdrawn = pending;
                pending = null;
            }
        }
        if (withdrawn != null) {
            withdrawn.complete(List.of());
        }
        synchronized (this) {
            if (ended || stopping || pending != null || mayBeGone()) {
                return; // the ticker comes back
            }
            var credit = maxTasks - held.size();
            if (credit <= 0) {
                return;
            }
            try {
                future = waiters.activate(workerId, topics, credit, lease, properties.getMaxWait());
            } catch (HttpTaskException e) {
                // OVERLOADED (max-waiting reached) or the dispatcher is stopping: the ticker tries again.
                log.debug("Could not wait for tasks for worker {}: {}", workerId, e.getMessage());
                return;
            }
            pending = future;
        }
        future.whenComplete((tasks, failure) -> delivered(future, tasks == null ? List.of() : tasks));
    }

    /**
     * Forgets the tasks whose leases ran out, and says whether one did in silence and the worker has not been heard
     * since, nor {@link #silence} has passed. Called holding {@code this}.
     */
    private boolean mayBeGone() {
        var now = service.now();
        var expired = held.values().stream().filter(h -> h.until() == null || !h.until().isAfter(now)).toList();
        if (doubtSince == null && expired.stream().anyMatch(h -> h.givenAt() - lastHeard > 0)) {
            doubtSince = System.nanoTime();
        }
        held.values().removeAll(expired);
        return doubtSince != null && System.nanoTime() - doubtSince < silence.toNanos();
    }

    private void delivered(CompletableFuture<List<HttpTask>> future, List<HttpTask> tasks) {
        var giveBack = new ArrayList<HttpTask>();
        synchronized (this) {
            if (pending == future) {
                pending = null;
            }
            if (ended || stopping || mayBeGone()) {
                giveBack.addAll(tasks);
            } else {
                for (var task : tasks) {
                    held.put(task.id(), new Held(task.attempt(), task.leaseToken(), task.leaseUntil(), System.nanoTime()));
                    if (!send(EngineMessage.newBuilder().setTask(toTask(task)).build())) {
                        held.remove(task.id());
                        giveBack.add(task);
                    }
                }
            }
        }
        if (!giveBack.isEmpty()) {
            // Never on the wire: back to the queue at once instead of waiting for the lease.
            service.release(giveBack);
        }
        arm();
    }

    /** The worker is stopping: withdraws the waiting activation; what the dispatcher hands over in that instant is given back. */
    private void stopGiving() {
        CompletableFuture<List<HttpTask>> waiting;
        synchronized (this) {
            stopping = true;
            waiting = pending;
        }
        log.info("Worker {} is stopping: it is given no more tasks over gRPC", workerId);
        if (waiting != null) {
            waiting.complete(List.of());
        }
    }

    private synchronized void forget(String taskId) {
        held.remove(taskId);
    }

    // -- the end -----------------------------------------------------------------------------------------

    /** Ends the stream from the engine's side (shutdown, a protocol error). */
    void close(Status status) {
        end();
        synchronized (out) {
            try {
                out.onError(status.asRuntimeException());
            } catch (RuntimeException e) {
                log.debug("Could not close the worker stream of {}: {}", workerId, e.toString());
            }
        }
    }

    private void end() {
        CompletableFuture<List<HttpTask>> waiting;
        int holding;
        synchronized (this) {
            if (ended) {
                return;
            }
            ended = true;
            waiting = pending;
            pending = null;
            holding = held.size();
            held.clear();
        }
        if (waiting != null) {
            // Frees the waiter; if the dispatcher handed it tasks first, delivered() gives them back.
            waiting.complete(List.of());
        }
        if (workerId != null) {
            log.info("Worker {} disconnected from gRPC{}", workerId, holding == 0 ? ""
                    : "; the " + holding + " task(s) it held are redelivered when their leases expire");
        }
        onEnd.accept(this);
    }

    // -- helpers -----------------------------------------------------------------------------------------

    synchronized boolean greeted() {
        return workerId != null;
    }

    synchronized int held() {
        return held.size();
    }

    private boolean send(EngineMessage message) {
        synchronized (out) {
            if (out.isCancelled()) {
                return false;
            }
            try {
                out.onNext(message);
                return true;
            } catch (RuntimeException e) {
                log.debug("Could not write to the worker stream of {}: {}", workerId, e.toString());
                return false;
            }
        }
    }

    private static EngineMessage error(long requestId, String taskId, String kind, String code, String message) {
        return EngineMessage.newBuilder().setError(io.mateu.workflow.worker.grpc.Error.newBuilder()
                .setRequestId(requestId).setTaskId(taskId == null ? "" : taskId).setKind(kind).setCode(code)
                .setMessage(message == null ? "" : message)).build();
    }

    private Duration leaseOf(long millis) {
        var asked = millis <= 0 ? properties.getDefaultLease() : Duration.ofMillis(millis);
        var capped = asked.compareTo(properties.getMaxLease()) <= 0 ? asked : properties.getMaxLease();
        return capped.compareTo(MIN_LEASE) < 0 ? MIN_LEASE : capped;
    }

    /** A JSON object of variables, or null for none. */
    static Map<String, Object> variables(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            var node = JSON.readTree(json);
            if (node == null || node.isNull()) {
                return null;
            }
            if (!node.isObject()) {
                throw new HttpTaskException(HttpTaskException.Reason.INVALID, "variables_json must be a JSON object");
            }
            return JSON.convertValue(node, MAP);
        } catch (HttpTaskException e) {
            throw e;
        } catch (Exception e) {
            throw new HttpTaskException(HttpTaskException.Reason.INVALID, "variables_json is not valid JSON: "
                    + e.getMessage());
        }
    }

    static Task toTask(HttpTask task) {
        var variables = new LinkedHashMap<String, String>();
        task.variables().forEach(variable -> variables.put(variable.name(), variable.value()));
        String json;
        try {
            json = JSON.writeValueAsString(variables);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot write the variables of task " + task.id(), e);
        }
        var builder = Task.newBuilder()
                .setId(task.id())
                .setProcessId(nn(task.processId()))
                .setWorkflowDefinitionId(nn(task.workflowDefinitionId()))
                .setStepId(nn(task.stepId()))
                .setTaskId(nn(task.taskId()))
                .setTopic(nn(task.topic()))
                .setVariablesJson(json)
                .setDelivery(task.deliveries())
                .setLeaseToken(nn(task.leaseToken()))
                .setDeadline(instant(task.leaseUntil()))
                .setInitiatorJson(nn(io.mateu.workflow.security.Initiator.toJson(task.initiator())))
                .setAssertion(nn(task.assertion()))
                .setInitiatorToken(nn(task.initiatorToken()));
        if (task.attempt() != null) {
            builder.setAttempt(task.attempt());
        }
        return builder.build();
    }

    private static String nn(String value) {
        return value == null ? "" : value;
    }

    /** The service's clock is UTC: a lease expiry as an ISO-8601 instant. */
    private static String instant(LocalDateTime utc) {
        return utc == null ? "" : utc.toInstant(ZoneOffset.UTC).toString();
    }
}
