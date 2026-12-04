package io.mateu.workflow.worker.api;

/**
 * A declared business failure of a task — one of the {@code errors} in its contract. Throwing it
 * from a {@link TaskHandler} fails the step with the {@link #code()} as the reason (via the
 * four-argument {@code WorkerReply.failed}), telling the process this outcome apart from an
 * unexpected exception. The generated code turns each contract error into a subclass.
 */
public class TaskFailure extends RuntimeException {

    private final String code;
    private final boolean retryable;
    private java.util.Map<String, Object> reported = java.util.Map.of();

    public TaskFailure(String code) {
        this(code, code);
    }

    public TaskFailure(String code, String reason) {
        this(code, reason, true);
    }

    /**
     * @param retryable false for a failure retrying cannot fix: the engine then fails the step at
     *                  once instead of spending its {@code retries} (see {@code FailureMarkers})
     */
    public TaskFailure(String code, String reason, boolean retryable) {
        super(reason);
        this.code = code;
        this.retryable = retryable;
    }

    /**
     * Variables to report <b>with</b> the failure — typically the reserved {@code __usage} (what the attempt
     * spent on models: a failed call still cost its tokens), which the engine records in its AI usage ledger.
     * Anything else is merged into the process like a completion's outputs, so keep it to what a failure
     * means to say. Returns this failure, to throw it in the same expression.
     */
    public TaskFailure reporting(java.util.Map<String, Object> variables) {
        this.reported = variables == null ? java.util.Map.of()
                : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(variables));
        return this;
    }

    /** The variables reported with the failure ({@link #reporting}); empty by default. */
    public java.util.Map<String, Object> reported() {
        return reported;
    }

    public boolean retryable() {
        return retryable;
    }

    /** The contract error code (a valid Java identifier), reported as the failure reason. */
    public String code() {
        return code;
    }

    /** The full reason reported to the engine: {@code <code>: <message>} when they differ. */
    public String reason() {
        var reason = getMessage() == null || getMessage().equals(code) ? code : code + ": " + getMessage();
        return retryable ? reason : io.mateu.workflow.worker.FailureMarkers.nonRetryable(reason);
    }
}
