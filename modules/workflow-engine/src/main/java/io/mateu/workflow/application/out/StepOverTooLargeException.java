package io.mateu.workflow.application.out;

import java.util.List;

/**
 * A pass over a process wrote more than its SQL database takes in one statement, and its transaction is lost. Made
 * again it would be refused again: whoever has no transaction open any more fails the step it was about
 * ({@code StepTooLargeService#failedAfter}), so the process says why it stopped.
 */
public class StepOverTooLargeException extends RuntimeException {

    private final String processId;
    private final List<String> started;

    /** @param started the step executions that had started by the end of the pass, stored or not */
    public StepOverTooLargeException(String processId, List<String> started, RuntimeException cause) {
        super("The step-over of process " + processId + " wrote more than one statement of the database takes", cause);
        this.processId = processId;
        this.started = List.copyOf(started);
    }

    public String processId() {
        return processId;
    }

    public List<String> started() {
        return started;
    }

    /** The one behind a failure, or null. */
    public static StepOverTooLargeException behind(Throwable failure) {
        for (int depth = 0; failure != null && depth < 20; depth++, failure = failure.getCause()) {
            if (failure instanceof StepOverTooLargeException found) {
                return found;
            }
        }
        return null;
    }
}
