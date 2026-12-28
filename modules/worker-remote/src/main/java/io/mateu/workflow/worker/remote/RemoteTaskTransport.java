package io.mateu.workflow.worker.remote;

import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;

import java.time.Duration;
import java.util.List;

/**
 * How a remote worker reaches the engine: the one thing that changes between HTTP long-polling (today)
 * and the server-push transports designed in {@code WORKER-TRANSPORTS-PLAN.md} (SSE, WebSocket, gRPC).
 * Everything else — concurrency, heartbeats, retries of replies, cancellation, shutdown, running the
 * handler through {@code TaskDispatcher} — is {@link RemoteWorker}'s and is the same for every transport.
 *
 * <p>The model is the engine's task queue: tasks are <b>leased</b> to a worker, <b>extended</b> while
 * they run, and answered once with the attempt they were handed. A pull transport (long-polling)
 * implements {@link #receive} as a request; a push transport buffers what the engine streams and hands
 * out at most {@code max} — the credit the worker grants — from {@link #receive}.
 *
 * <p>Implementations must be thread-safe: {@link #receive} runs on the poller thread while replies and
 * lease extensions run on task and heartbeat threads. Every call either succeeds, reports the task gone,
 * or throws {@link RemoteTransportException} saying whether trying again may help.
 */
public interface RemoteTaskTransport extends AutoCloseable {

    /**
     * Called once before the first {@link #receive}. A transport that hears about cancellations out of band
     * (a server push) reports them to {@code cancellations}; one that learns them from lease extensions
     * (HTTP) need not.
     */
    default void start(CancellationListener cancellations) {
    }

    /**
     * Up to {@code max} tasks of the given topics, leased to this worker for {@code lease}, waiting up to
     * {@code wait} when there are none. An empty list means the wait ran out.
     *
     * @throws RemoteTransportException the engine could not be reached or refused the request
     * @throws InterruptedException     the worker is stopping
     */
    List<RemoteTask> receive(List<String> topics, int max, Duration lease, Duration wait)
            throws RemoteTransportException, InterruptedException;

    /** Reports the task done with its output variables. */
    ReplyOutcome complete(RemoteTask task, List<Variable> variables) throws RemoteTransportException;

    /**
     * Reports the task failed. {@code reason} is the dispatcher's — {@code <code>: <message>}, possibly
     * marked {@code FailureMarkers.NON_RETRYABLE}, which the transport maps to the engine's
     * "do not spend the step's retries".
     */
    ReplyOutcome fail(RemoteTask task, String reason) throws RemoteTransportException;

    /**
     * Writes a log line on the running task's step (2.50). A transport that cannot carry it throws
     * {@link UnsupportedOperationException}; the worker then drops the line.
     */
    default ReplyOutcome log(RemoteTask task, MessageType type, String message) throws RemoteTransportException {
        throw new UnsupportedOperationException(describe() + " does not carry log lines");
    }

    /** Attaches a resource (a named http(s) link) to the running task's process (2.50). As {@link #log}. */
    default ReplyOutcome resource(RemoteTask task, String name, String url) throws RemoteTransportException {
        throw new UnsupportedOperationException(describe() + " does not carry resources");
    }

    /** Merges variables into the running task's process now (2.50). As {@link #log}. */
    default ReplyOutcome variables(RemoteTask task, List<Variable> variables) throws RemoteTransportException {
        throw new UnsupportedOperationException(describe() + " does not carry variable updates");
    }

    /** Extends the task's lease to now + {@code extension}, learning on the way whether it was cancelled. */
    LeaseStatus extend(RemoteTask task, Duration extension) throws RemoteTransportException;

    /**
     * The worker is stopping and asks for nothing more: a transport whose {@link #receive} is a request the engine
     * holds (long-polling) tells the engine to end it now, so no task is leased to a request nobody will read. The
     * {@link #receive} in progress then returns, possibly with tasks leased just before. Best effort: an engine that
     * does not know the call (before 2.51) lets the request run to its wait.
     *
     * <p>A transport the engine {@link #pushes()} to tells it to push nothing more, and gives back what it was pushed
     * and nobody has received. It must not wait long for an answer: the worker is on its way out.
     */
    default void deactivate() throws RemoteTransportException {
    }

    /** Whether the engine sends tasks without being asked each time, so it has to be told that the worker is stopping. */
    default boolean pushes() {
        return false;
    }

    /**
     * Gives back a task this worker was handed and will not run (it is stopping): the engine offers it to another
     * worker now instead of when its lease expires. Best effort: when it fails, the lease expires as before.
     */
    default void release(RemoteTask task) throws RemoteTransportException {
    }

    /** What this transport talks to, for logs: {@code HTTP long-polling to https://…}. Never a secret. */
    String describe();

    /** Releases connections. The worker calls it last, after its tasks are done or abandoned. */
    @Override
    default void close() {
    }

    /** What became of a reply. */
    enum ReplyOutcome {
        /** The engine took it. */
        ACCEPTED,
        /** The engine no longer wants it: answered already, cancelled, or the attempt was replaced. Drop it. */
        GONE
    }

    /** What a lease extension found. */
    enum LeaseStatus {
        /** Still ours. */
        ACTIVE,
        /** The engine cancelled the task: stop, report nothing. */
        CANCELLED,
        /** The lease expired and the task went to someone else, or it is gone: stop, report nothing. */
        LOST
    }

    /** Where a push transport reports the cancellations it hears about. */
    @FunctionalInterface
    interface CancellationListener {
        void cancelled(String taskId);
    }
}
