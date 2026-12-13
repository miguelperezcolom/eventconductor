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

    public RemoteTransportException(String message, boolean retryable, Duration retryAfter, int status, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
        this.retryAfter = retryAfter;
        this.status = status;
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

    /** The transport's status code (an HTTP status), or 0 when the call never got an answer. */
    public int status() {
        return status;
    }
}
