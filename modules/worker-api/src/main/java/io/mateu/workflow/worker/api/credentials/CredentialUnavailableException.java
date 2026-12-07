package io.mateu.workflow.worker.api.credentials;

/**
 * A credential that cannot be used now.
 *
 * @see #retryable()
 */
public class CredentialUnavailableException extends RuntimeException {

    /** Why: {@code UNKNOWN}, {@code DISABLED}, {@code NEEDS_REAUTH}, {@code STORE_DISABLED}, {@code UNREACHABLE}. */
    private final String reason;

    public CredentialUnavailableException(String reason, String message) {
        super(message);
        this.reason = reason;
    }

    public CredentialUnavailableException(String reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }

    /** Only an unreachable store is worth retrying: the others need a person. */
    public boolean retryable() {
        return "UNREACHABLE".equals(reason);
    }
}
