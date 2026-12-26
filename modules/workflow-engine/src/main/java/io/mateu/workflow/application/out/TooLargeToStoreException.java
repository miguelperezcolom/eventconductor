package io.mateu.workflow.application.out;

/**
 * What was to be saved is larger than the store can hold. Saving it again would be refused again, so whoever was moving
 * a process says so on the step it was about, instead of leaving it waiting for good.
 */
public class TooLargeToStoreException extends RuntimeException {

    /** Opens the reason in the process's log. */
    public static final String CODE = "VARIABLES_TOO_LARGE";

    private final String documentId;

    /** @param documentId the process or step execution that was being saved */
    public TooLargeToStoreException(String documentId, String limit, Throwable cause) {
        super(CODE + ": the process's variables do not fit in the store: " + limit, cause);
        this.documentId = documentId;
    }

    public String documentId() {
        return documentId;
    }
}
