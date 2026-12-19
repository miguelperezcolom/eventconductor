package io.mateu.workflow.worker.remote;

import java.time.Duration;

/**
 * A transport call that did not go through. {@link #retryable()} says whether the same call may succeed
 * later — the engine is down, restarting, overloaded or unreachable — as opposed to a refusal that will
 * not change by itself (a wrong credential, a malformed request).
 */
public class RemoteTransportException extends Exception {

    private final boolean retryable;
    private final Duration retryAfter;
    private final int status;
    private final boolean invalid;

    public RemoteTransportException(String message, boolean retryable, Duration retryAfter, int status, Throwable cause) {
        this(message, retryable, retryAfter, status, cause, false);
    }

    private RemoteTransportException(String message, boolean retryable, Duration retryAfter, int status,
                                     Throwable cause, boolean invalid) {
        super(message, cause);
        this.retryable = retryable;
        this.retryAfter = retryAfter;
        this.status = status;
        this.invalid = invalid;
    }

    /**
     * The engine (or the transport, before sending) refused the call for what it carries — an output over the
     * engine's limits, a message too large for the channel. Never retryable; see {@link #invalid()}.
     *
     * @param status the transport's status code, 0 when there is none
     */
    public static RemoteTransportException invalid(String message, int status) {
        return new RemoteTransportException(message, false, null, status, null, true);
    }

    public RemoteTransportException(String message, boolean retryable) {
        this(message, retryable, null, 0, null);
    }

    public boolean retryable() {
        return retryable;
    }

    /** How long the engine asked to wait before trying again ({@code Retry-After}); null when it did not say. */
    public Duration retryAfter() {
        return retryAfter;
    }

    /**
     * Whether it is the content of the call that was refused, as opposed to the caller (a wrong credential) or
     * the moment: the same call will be refused again, but another one — a failure in place of the completion
     * nobody will take — may go through. That is what {@code RemoteWorker} does with a refused completion.
     */
    public boolean invalid() {
        return invalid;
    }

    /** The transport's status code (an HTTP status), or 0 when the call never got an answer. */
    public int status() {
        return status;
    }
}
