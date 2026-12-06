package io.mateu.workflow.application.trystep;

/** Why a try-a-step request was refused, and the HTTP status the controller answers it with. */
public class TryStepException extends RuntimeException {

    /** What went wrong, each with the status it maps to. */
    public enum Kind {
        /** {@code workflow.try.enabled} is off: the endpoint does not exist (404). */
        DISABLED(404),
        /** No identified caller, or one without the required roles (403). */
        FORBIDDEN(403),
        /** A bad request: no definition, an invalid one, an unknown step, an unknown mode (400). */
        INVALID(400),
        /** The step type cannot be rendered or executed this way (400). */
        UNSUPPORTED(400),
        /** No handler for the step's task runs in this JVM, so it cannot be executed here (501). */
        NOT_SERVED(501),
        /** The caller's tries per minute are spent (429). */
        RATE_LIMITED(429);

        public final int status;

        Kind(int status) {
            this.status = status;
        }
    }

    private final Kind kind;
    private final long retryAfterSeconds;

    public TryStepException(Kind kind, String message) {
        this(kind, message, 0);
    }

    public TryStepException(Kind kind, String message, long retryAfterSeconds) {
        super(message);
        this.kind = kind;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** RATE_LIMITED: the seconds until the caller's budget refills. */
    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public Kind kind() {
        return kind;
    }
}
