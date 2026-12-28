package io.mateu.workflow.worker.remote.grpc;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.ChannelCredentials;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.worker.FailureMarkers;
import io.mateu.workflow.worker.grpc.Complete;
import io.mateu.workflow.worker.grpc.EngineMessage;
import io.mateu.workflow.worker.grpc.Fail;
import io.mateu.workflow.worker.grpc.Heartbeat;
import io.mateu.workflow.worker.grpc.Hello;
import io.mateu.workflow.worker.grpc.Log;
import io.mateu.workflow.worker.grpc.Release;
import io.mateu.workflow.worker.grpc.Resource;
import io.mateu.workflow.worker.grpc.Stopping;
import io.mateu.workflow.worker.grpc.Task;
import io.mateu.workflow.worker.grpc.Variables;
import io.mateu.workflow.worker.grpc.WorkerMessage;
import io.mateu.workflow.worker.grpc.WorkerStreamGrpc;
import io.mateu.workflow.worker.remote.RemoteTask;
import io.mateu.workflow.worker.remote.RemoteTaskTransport;
import io.mateu.workflow.worker.remote.RemoteTransportException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The engine's gRPC worker door ({@code worker.proto}, {@code WorkerStream.Connect}): one bidirectional
 * stream that carries everything — the engine pushes tasks already leased to this worker, the worker sends
 * completions, failures and heartbeats (and log lines, resources and variables) on the same stream.
 *
 * <ul>
 *   <li><b>Credit.</b> {@code Hello.max_tasks} is the worker's concurrency: the engine never holds more than
 *       that many tasks leased to this stream and unanswered. Pushed tasks wait in a local buffer until
 *       {@link #receive} hands them out ({@code max} at a time, the worker's free slots); a buffered task whose
 *       lease ran out before a slot freed is dropped — the engine has given it to someone else by then.</li>
 *   <li><b>Calls.</b> Every message carries a {@code request_id}; the engine answers each with an Ack, an Error
 *       or (a heartbeat) Cancelled echoing it, which is what {@link #complete}, {@link #fail} and
 *       {@link #extend} wait for (up to {@code requestTimeout}). Error codes map as the HTTP statuses do:
 *       NOT_FOUND / STALE_ATTEMPT / LEASE_LOST / CANCELLED mean the task is gone, UNAVAILABLE is retryable.</li>
 *   <li><b>Stopping.</b> {@link #deactivate} tells the engine to push nothing more and gives back what waits in the
 *       buffer; a task that was on its way is given back as it arrives. An engine that knows neither message
 *       answers so, and those tasks wait for their leases, as they did.</li>
 *   <li><b>Connection.</b> The stream is opened by the first {@link #receive} (or reply) and opened again by the
 *       next one after it broke; a broken stream surfaces as a retryable {@link RemoteTransportException}, so the
 *       worker's back-off and "lost / reached the engine" logging apply as for HTTP. A refused credential
 *       ({@code UNAUTHENTICATED}) is not retryable. Tasks already handed out keep running across a reconnect:
 *       a reply is valid on any stream (it names the task, attempt and lease).</li>
 * </ul>
 *
 * Credentials travel as {@code x-api-key} call metadata, plus the configured extra headers as metadata.
 */
public final class GrpcStreamTransport implements RemoteTaskTransport {

    private static final Logger log = LoggerFactory.getLogger(GrpcStreamTransport.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Metadata.Key<String> API_KEY = Metadata.Key.of("x-api-key", Metadata.ASCII_STRING_MARSHALLER);
    private static final Set<String> GONE = Set.of("NOT_FOUND", "STALE_ATTEMPT", "LEASE_LOST", "CANCELLED");
    private static final Set<String> RETRYABLE = Set.of("UNAVAILABLE", "OVERLOADED", "INTERNAL");
    /** The engine refuses what the message carries: sending it again cannot work (see RemoteTransportException). */
    private static final Set<String> INVALID = Set.of("INVALID", "REJECTED");

    /** The largest message unless configured: the engine's own default ({@code workflow.workers.grpc.max-inbound-message-size}). */
    public static final int DEFAULT_MAX_MESSAGE_SIZE = 16 * 1024 * 1024;

    /**
     * How to reach the engine.
     *
     * @param maxMessageSize the largest message, in bytes, this worker takes from the engine — and sends: a
     *                       larger completion is refused here rather than breaking the stream. gRPC's own
     *                       default (4 MiB) is under what a task may carry (8 MiB of variables), and a task
     *                       over it broke the stream at every redelivery. 0 or less: {@link #DEFAULT_MAX_MESSAGE_SIZE}
     */
    public record Config(String target, boolean tls, String apiKey, Map<String, String> headers, String workerId,
                         int maxTasks, Duration connectTimeout, Duration requestTimeout, int maxMessageSize) {

        /** With the default message size. */
        public Config(String target, boolean tls, String apiKey, Map<String, String> headers, String workerId,
                      int maxTasks, Duration connectTimeout, Duration requestTimeout) {
            this(target, tls, apiKey, headers, workerId, maxTasks, connectTimeout, requestTimeout, 0);
        }

        public Config {
            maxMessageSize = maxMessageSize <= 0 ? DEFAULT_MAX_MESSAGE_SIZE : maxMessageSize;
            if (target == null || target.isBlank()) {
                throw new IllegalArgumentException("eventconductor.worker.remote.grpc.target is required with "
                        + "delivery=grpc: the engine's gRPC worker port, e.g. engine.example.com:9095");
            }
            target = target.trim();
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            maxTasks = Math.max(1, maxTasks);
            connectTimeout = connectTimeout == null ? Duration.ofSeconds(10) : connectTimeout;
            requestTimeout = requestTimeout == null ? Duration.ofSeconds(30) : requestTimeout;
        }
    }

    private final Config config;
    /** Opens the channel again after {@link #close()}; null for a channel of the caller's. */
    private final Supplier<ManagedChannel> channels;
    private final boolean ownsChannel;
    private final Metadata metadata;
    private volatile ManagedChannel channel;
    private volatile WorkerStreamGrpc.WorkerStreamStub stub;
    private final AtomicLong requests = new AtomicLong();

    /** Pushed tasks not handed out yet; guarded by itself, which also signals arrivals and stream ends. */
    private final ArrayDeque<Buffered> buffer = new ArrayDeque<>();
    private final Object connecting = new Object();
    private volatile Stream current;
    private volatile CancellationListener cancellations = taskId -> {
    };
    private volatile List<String> topics;
    private volatile Duration lease;
    private volatile boolean closed;
    /** Written holding {@link #buffer}: from then on nothing is added to it. */
    private volatile boolean stopping;

    public GrpcStreamTransport(Config config) {
        this(config, () -> Grpc.newChannelBuilder(config.target(), credentials(config.tls()))
                .keepAliveTime(30, TimeUnit.SECONDS)
                .keepAliveTimeout(10, TimeUnit.SECONDS)
                .maxInboundMessageSize(config.maxMessageSize())
                .build(), null, true);
    }

    /** Over a channel of the caller's (an in-process one in tests); {@code owns}: close it on {@link #close()}. */
    public GrpcStreamTransport(Config config, ManagedChannel channel, boolean owns) {
        this(config, null, channel, owns);
    }

    private GrpcStreamTransport(Config config, Supplier<ManagedChannel> channels, ManagedChannel channel, boolean owns) {
        this.config = config;
        this.channels = channels;
        this.ownsChannel = owns;
        this.metadata = new Metadata();
        config.headers().forEach((name, value) -> {
            if (name != null && value != null) {
                metadata.put(Metadata.Key.of(name.toLowerCase(Locale.ROOT), Metadata.ASCII_STRING_MARSHALLER), value);
            }
        });
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            metadata.put(API_KEY, config.apiKey());
        }
        use(channel == null ? channels.get() : channel);
    }

    private void use(ManagedChannel channel) {
        this.channel = channel;
        this.stub = WorkerStreamGrpc.newStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
    }

    private static ChannelCredentials credentials(boolean tls) {
        return tls ? TlsChannelCredentials.create() : InsecureChannelCredentials.create();
    }

    @Override
    public void start(CancellationListener cancellations) {
        this.cancellations = cancellations == null ? taskId -> {
        } : cancellations;
        // Stopped and started again: its channel was shut down.
        synchronized (connecting) {
            if (channels != null && channel.isShutdown()) {
                use(channels.get());
            }
            if (closed) {
                current = null;
                closed = false;
            }
        }
        synchronized (buffer) {
            stopping = false;
        }
    }

    // -- receiving ---------------------------------------------------------------------------------------

    @Override
    public List<RemoteTask> receive(List<String> topics, int max, Duration lease, Duration wait)
            throws RemoteTransportException, InterruptedException {
        if (stopping) {
            return List.of();
        }
        this.topics = List.copyOf(topics);
        this.lease = lease;
        var stream = connected();
        var deadline = System.nanoTime() + Math.max(0, wait.toNanos());
        synchronized (buffer) {
            while (true) {
                if (stopping) {
                    return List.of();
                }
                dropExpired();
                if (!buffer.isEmpty()) {
                    var tasks = new ArrayList<RemoteTask>(Math.min(max, buffer.size()));
                    while (tasks.size() < max && !buffer.isEmpty()) {
                        tasks.add(buffer.poll().task());
                    }
                    return tasks;
                }
                if (stream.ended) {
                    throw broken(stream.failure);
                }
                var remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return List.of();
                }
                TimeUnit.NANOSECONDS.timedWait(buffer, remaining);
            }
        }
    }

    /**
     * Buffered tasks whose lease ran out before a slot freed: the engine has offered them to others. Measured on
     * this JVM's monotonic clock from the task's arrival, for the lease this worker asked for — never by comparing
     * the engine's {@code deadline} with the local wall clock, which a few minutes of skew between the two machines
     * would turn into dropping every task on arrival (or keeping dead ones).
     */
    private void dropExpired() {
        var now = System.nanoTime();
        buffer.removeIf(entry -> {
            var expired = entry.expiredAt(now);
            if (expired) {
                log.info("Task {} waited for a free slot past its lease; dropped (the engine redelivers it)",
                        entry.task().describe());
            }
            return expired;
        });
    }

    /** A pushed task and when it arrived ({@link System#nanoTime()}), with the lease it was pushed under. */
    record Buffered(RemoteTask task, long arrivedAt, Duration lease) {

        boolean expiredAt(long now) {
            return lease != null && !lease.isZero() && !lease.isNegative() && now - arrivedAt >= lease.toNanos();
        }
    }

    // -- stopping ----------------------------------------------------------------------------------------

    @Override
    public boolean pushes() {
        return true;
    }

    @Override
    public void deactivate() {
        List<Buffered> unread;
        synchronized (buffer) {
            stopping = true;
            unread = List.copyOf(buffer);
            buffer.clear();
            buffer.notifyAll();
        }
        var stream = current;
        if (stream != null && !stream.ended) {
            stream.sendAndForget(STOPPING);
            unread.forEach(entry -> stream.giveBack(entry.task()));
        }
    }

    /** Pushed tasks nobody has received (for tests). */
    int buffered() {
        synchronized (buffer) {
            return buffer.size();
        }
    }

    @Override
    public void release(RemoteTask task) throws RemoteTransportException {
        outcome("release", task, call(WorkerMessage.newBuilder().setRelease(released(task))));
    }

    private static final WorkerMessage STOPPING = WorkerMessage.newBuilder().setStopping(Stopping.getDefaultInstance()).build();

    private static Release released(RemoteTask task) {
        return Release.newBuilder().setTaskId(task.id()).setLeaseToken(task.leaseToken() == null ? "" : task.leaseToken()).build();
    }

    // -- replies -----------------------------------------------------------------------------------------

    @Override
    public ReplyOutcome complete(RemoteTask task, List<Variable> variables) throws RemoteTransportException {
        var complete = Complete.newBuilder().setTaskId(task.id()).setVariablesJson(json(toMap(variables)));
        if (task.leaseToken() != null) {
            complete.setLeaseToken(task.leaseToken());
        }
        if (task.attempt() != null) {
            complete.setAttempt(task.attempt());
        }
        return outcome("complete", task, call(WorkerMessage.newBuilder().setComplete(complete)));
    }

    @Override
    public ReplyOutcome fail(RemoteTask task, String reason) throws RemoteTransportException {
        // As over HTTP: the dispatcher's reason is "<code>: <message>"; its non-retryable marker becomes the flag.
        var retryable = !FailureMarkers.isNonRetryable(reason);
        var text = retryable || reason == null ? reason : reason.substring(FailureMarkers.NON_RETRYABLE.length());
        var fail = Fail.newBuilder().setTaskId(task.id()).setCode(text == null || text.isBlank() ? "ERROR" : text)
                .setRetryable(retryable);
        if (task.leaseToken() != null) {
            fail.setLeaseToken(task.leaseToken());
        }
        if (task.attempt() != null) {
            fail.setAttempt(task.attempt());
        }
        return outcome("fail", task, call(WorkerMessage.newBuilder().setFail(fail)));
    }

    @Override
    public LeaseStatus extend(RemoteTask task, Duration extension) throws RemoteTransportException {
        var answer = call(WorkerMessage.newBuilder().setHeartbeat(Heartbeat.newBuilder().setTaskId(task.id())
                .setLeaseToken(task.leaseToken() == null ? "" : task.leaseToken()).setExtendMs(extension.toMillis())));
        return switch (answer.getKindCase()) {
            case ACK -> LeaseStatus.ACTIVE;
            case CANCELLED -> LeaseStatus.CANCELLED;
            case ERROR -> {
                var code = answer.getError().getCode();
                if ("CANCELLED".equals(code)) {
                    yield LeaseStatus.CANCELLED;
                }
                if (GONE.contains(code)) {
                    yield LeaseStatus.LOST;
                }
                throw refused("heartbeat", answer.getError());
            }
            default -> throw new RemoteTransportException("unexpected answer to a heartbeat: " + answer.getKindCase(), true);
        };
    }

    // -- reports while the task runs (log lines, resources, variables) -----------------------------------
    // Answered like replies (Ack, or an Error whose code maps the same way); RemoteWorker sends each once,
    // best effort, and never fails the task over one.

    @Override
    public ReplyOutcome log(RemoteTask task, MessageType type, String message) throws RemoteTransportException {
        var level = type == null ? Log.Level.INFO : switch (type) {
            case Error -> Log.Level.ERROR;
            case Warning -> Log.Level.WARNING;
            default -> Log.Level.INFO;
        };
        var builder = Log.newBuilder().setTaskId(task.id()).setLevel(level).setMessage(message == null ? "" : message);
        if (task.leaseToken() != null) {
            builder.setLeaseToken(task.leaseToken());
        }
        if (task.attempt() != null) {
            builder.setAttempt(task.attempt());
        }
        return outcome("log line", task, call(WorkerMessage.newBuilder().setLog(builder)));
    }

    @Override
    public ReplyOutcome resource(RemoteTask task, String name, String url) throws RemoteTransportException {
        var builder = Resource.newBuilder().setTaskId(task.id()).setName(name == null ? "" : name)
                .setUrl(url == null ? "" : url);
        if (task.leaseToken() != null) {
            builder.setLeaseToken(task.leaseToken());
        }
        if (task.attempt() != null) {
            builder.setAttempt(task.attempt());
        }
        return outcome("resource", task, call(WorkerMessage.newBuilder().setResource(builder)));
    }

    @Override
    public ReplyOutcome variables(RemoteTask task, List<Variable> variables) throws RemoteTransportException {
        var builder = Variables.newBuilder().setTaskId(task.id()).setVariablesJson(json(toMap(variables)));
        if (task.leaseToken() != null) {
            builder.setLeaseToken(task.leaseToken());
        }
        if (task.attempt() != null) {
            builder.setAttempt(task.attempt());
        }
        return outcome("variable update", task, call(WorkerMessage.newBuilder().setVariables(builder)));
    }

    private static Map<String, String> toMap(List<Variable> variables) {
        var values = new LinkedHashMap<String, String>();
        for (var variable : variables == null ? List.<Variable>of() : variables) {
            if (variable != null && variable.name() != null) {
                values.put(variable.name(), variable.value());
            }
        }
        return values;
    }

    // -- the stream --------------------------------------------------------------------------------------

    private ReplyOutcome outcome(String what, RemoteTask task, EngineMessage answer) throws RemoteTransportException {
        return switch (answer.getKindCase()) {
            case ACK -> ReplyOutcome.ACCEPTED;
            case ERROR -> {
                if (GONE.contains(answer.getError().getCode())) {
                    yield ReplyOutcome.GONE;
                }
                throw refused(what, answer.getError());
            }
            default -> throw new RemoteTransportException("unexpected answer to the " + what + " of task "
                    + task.id() + ": " + answer.getKindCase(), true);
        };
    }

    /** Sends a message on the stream (opening it if needed) and waits for the engine's answer to it. */
    private EngineMessage call(WorkerMessage.Builder message) throws RemoteTransportException {
        var id = requests.incrementAndGet();
        var request = message.setRequestId(id).build();
        if (request.getSerializedSize() > config.maxMessageSize()) {
            // Sent, it would break the stream (the engine's server refuses it) and be sent again after every
            // reconnect. Refused here as what it is: a message nobody will take.
            throw RemoteTransportException.invalid("a " + request.getKindCase().name().toLowerCase(Locale.ROOT)
                    + " message of " + request.getSerializedSize() + " bytes is over the " + config.maxMessageSize()
                    + " byte limit of the gRPC stream (eventconductor.worker.remote.grpc.max-message-size, and the "
                    + "engine's workflow.workers.grpc.max-inbound-message-size)", 0);
        }
        var stream = connected();
        var answer = new CompletableFuture<EngineMessage>();
        stream.pending.put(id, answer);
        try {
            if (stream.ended) {
                throw broken(stream.failure);
            }
            stream.send(request);
            return answer.get(config.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new RemoteTransportException("the engine did not answer within " + config.requestTimeout(), true,
                    null, 0, e);
        } catch (ExecutionException e) {
            throw broken(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RemoteTransportException("interrupted", false, null, 0, e);
        } catch (RuntimeException e) {
            throw broken(e);
        } finally {
            stream.pending.remove(id);
        }
    }

    /** The open stream, or a new one (Hello sent and acknowledged). */
    private Stream connected() throws RemoteTransportException {
        var stream = current;
        if (stream != null && !stream.ended) {
            return stream;
        }
        synchronized (connecting) {
            stream = current;
            if (stream != null && !stream.ended) {
                return stream;
            }
            if (closed) {
                throw new RemoteTransportException("the transport is closed", false);
            }
            var serving = topics;
            if (serving == null || serving.isEmpty()) {
                throw new RemoteTransportException("no topics to serve yet: the stream opens on the first receive", true);
            }
            var opened = new Stream();
            opened.requests = (ClientCallStreamObserver<WorkerMessage>) stub.connect(opened);
            var hello = Hello.newBuilder().setWorkerId(config.workerId()).addAllTopics(serving)
                    .setMaxTasks(config.maxTasks()).setLeaseMs(lease == null ? 0 : lease.toMillis());
            try {
                opened.send(WorkerMessage.newBuilder().setRequestId(requests.incrementAndGet()).setHello(hello).build());
                if (stopping) {
                    opened.sendAndForget(STOPPING); // opened for the answers of what is still running
                }
                opened.ready.get(config.connectTimeout().toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                opened.cancel("no answer to Hello");
                throw new RemoteTransportException("the engine did not answer the stream's Hello within "
                        + config.connectTimeout(), true, null, 0, e);
            } catch (ExecutionException e) {
                opened.cancel("Hello refused");
                throw broken(e.getCause());
            } catch (InterruptedException e) {
                opened.cancel("interrupted");
                Thread.currentThread().interrupt();
                throw new RemoteTransportException("interrupted", false, null, 0, e);
            } catch (RuntimeException e) {
                opened.cancel("could not send Hello");
                throw broken(e);
            }
            current = opened;
            return opened;
        }
    }

    /** One {@code Connect} call: the engine's messages in, the worker's out. */
    private final class Stream implements StreamObserver<EngineMessage> {
        private ClientCallStreamObserver<WorkerMessage> requests;
        private final CompletableFuture<Void> ready = new CompletableFuture<>();
        private final Map<Long, CompletableFuture<EngineMessage>> pending = new ConcurrentHashMap<>();
        private volatile boolean ended;
        private volatile Throwable failure;

        void send(WorkerMessage message) {
            synchronized (this) {
                requests.onNext(message);
            }
        }

        /** Without a request id: nobody waits for the answer, and one that never comes changes nothing. */
        void sendAndForget(WorkerMessage message) {
            try {
                send(message);
            } catch (RuntimeException e) {
                log.debug("Could not send {} to the engine: {}", message.getKindCase(), e.toString());
            }
        }

        void giveBack(RemoteTask task) {
            log.info("Task {} was not started before stopping; it is given back to the engine", task.describe());
            sendAndForget(WorkerMessage.newBuilder().setRelease(released(task)).build());
        }

        void cancel(String why) {
            try {
                requests.cancel(why, null);
            } catch (RuntimeException e) {
                log.debug("Cancelling the stream failed", e);
            }
        }

        void complete() {
            synchronized (this) {
                requests.onCompleted();
            }
        }

        @Override
        public void onNext(EngineMessage message) {
            switch (message.getKindCase()) {
                case TASK -> {
                    var task = toTask(message.getTask());
                    synchronized (buffer) {
                        if (!stopping) {
                            buffer.add(new Buffered(task, System.nanoTime(), lease));
                            buffer.notifyAll();
                            return;
                        }
                    }
                    giveBack(task);
                }
                case ACK -> {
                    if ("hello".equals(message.getAck().getKind())) {
                        ready.complete(null);
                    }
                    answer(message.getAck().getRequestId(), message);
                }
                case ERROR -> {
                    var error = message.getError();
                    if ("hello".equals(error.getKind())) {
                        ready.completeExceptionally(new IllegalStateException(error.getCode() + ": " + error.getMessage()));
                    }
                    if (answer(error.getRequestId(), message)) {
                        return;
                    }
                    if ("unknown".equals(error.getKind())) {
                        log.debug("The engine (an earlier version?) does not know a message of this worker's: {}",
                                error.getMessage());
                    } else {
                        log.warn("The engine refused the {} of task {}: {} {}", error.getKind(), error.getTaskId(),
                                error.getCode(), error.getMessage());
                    }
                }
                case CANCELLED -> {
                    if (!answer(message.getCancelled().getRequestId(), message)) {
                        cancellations.cancelled(message.getCancelled().getTaskId());
                    }
                }
                default -> log.debug("Ignoring an unknown message from the engine: {}", message.getKindCase());
            }
        }

        private boolean answer(long requestId, EngineMessage message) {
            var waiting = requestId == 0 ? null : pending.remove(requestId);
            if (waiting == null) {
                return false;
            }
            waiting.complete(message);
            return true;
        }

        @Override
        public void onError(Throwable t) {
            end(t);
        }

        @Override
        public void onCompleted() {
            end(Status.UNAVAILABLE.withDescription("the engine closed the stream").asRuntimeException());
        }

        private void end(Throwable t) {
            failure = t;
            ended = true;
            ready.completeExceptionally(t);
            pending.values().forEach(waiting -> waiting.completeExceptionally(t));
            synchronized (buffer) {
                buffer.notifyAll();
            }
        }
    }

    // -- mapping -----------------------------------------------------------------------------------------

    private RemoteTransportException broken(Throwable cause) {
        var status = cause == null ? Status.UNAVAILABLE : Status.fromThrowable(cause);
        var code = status.getCode();
        var retryable = switch (code) {
            case UNAUTHENTICATED, PERMISSION_DENIED, INVALID_ARGUMENT, FAILED_PRECONDITION, UNIMPLEMENTED -> false;
            default -> true;
        };
        var hint = code == Status.Code.UNAUTHENTICATED || code == Status.Code.PERMISSION_DENIED
                ? " (check eventconductor.worker.remote.api-key and headers.*)"
                : code == Status.Code.UNIMPLEMENTED ? " (is workflow.workers.grpc.enabled=true on the engine, and the target its gRPC worker port?)" : "";
        var description = status.getDescription() != null ? status.getDescription()
                : cause instanceof StatusRuntimeException || cause == null ? "" : cause.toString();
        var retryAfter = code == Status.Code.RESOURCE_EXHAUSTED ? Duration.ofSeconds(1) : null;
        return new RemoteTransportException("gRPC stream to " + config.target() + ": " + code
                + (description.isBlank() ? "" : " — " + description) + hint, retryable, retryAfter, 0, cause);
    }

    private static RemoteTransportException refused(String what, io.mateu.workflow.worker.grpc.Error error) {
        var message = "the engine refused the " + what + ": " + error.getCode()
                + (error.getMessage().isBlank() ? "" : " — " + error.getMessage());
        if (INVALID.contains(error.getCode())) {
            return RemoteTransportException.invalid(message, 0);
        }
        return new RemoteTransportException(message, RETRYABLE.contains(error.getCode()));
    }

    static RemoteTask toTask(Task task) {
        var variables = new ArrayList<Variable>();
        if (!task.getVariablesJson().isBlank()) {
            try {
                JSON.readTree(task.getVariablesJson()).properties().forEach(field -> {
                    var value = field.getValue();
                    variables.add(new Variable(field.getKey(), value == null || value.isNull() ? null
                            : value.isTextual() ? value.asText() : value.toString()));
                });
            } catch (Exception e) {
                log.warn("Task {} came with unreadable variables: {}", task.getId(), e.getMessage());
            }
        }
        return new RemoteTask(task.getId(), blankToNull(task.getProcessId()), blankToNull(task.getWorkflowDefinitionId()),
                blankToNull(task.getStepId()), blankToNull(task.getTaskId()), blankToNull(task.getTopic()), variables,
                task.hasAttempt() ? task.getAttempt() : null, Math.max(1, task.getDelivery()),
                blankToNull(task.getLeaseToken()), blankToNull(task.getDeadline()),
                io.mateu.workflow.security.Initiator.fromJson(task.getInitiatorJson()),
                blankToNull(task.getAssertion()),
                blankToNull(task.getInitiatorToken()));
    }

    private static String blankToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static String json(Map<String, String> values) {
        try {
            return JSON.writeValueAsString(values);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String describe() {
        return "gRPC stream to " + config.target() + (config.tls() ? " (TLS)" : " (plaintext)");
    }

    /** Ends the stream (the engine leaves what this worker still holds to its leases) and the channel. */
    @Override
    public void close() {
        closed = true;
        var stream = current;
        if (stream != null && !stream.ended) {
            try {
                stream.complete();
            } catch (RuntimeException e) {
                log.debug("Closing the stream failed", e);
            }
        }
        if (ownsChannel) {
            channel.shutdown();
            try {
                if (!channel.awaitTermination(2, TimeUnit.SECONDS)) {
                    channel.shutdownNow();
                }
            } catch (InterruptedException e) {
                channel.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }
}
