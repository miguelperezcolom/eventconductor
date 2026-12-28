package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.UserFacingException;
import io.mateu.workflow.application.services.ProcessOperationsService.ProcessStateConflictException;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;

/**
 * A refusal the console shows as what it is. Mateu treats any exception it is not told is meant for the user as a
 * bug: "Something went wrong" with a reference id. A {@link FlowAuthorizationDeniedException} is not a bug — it names
 * the grant the caller lacks (a role, a scope, a namespace) — so the console hands it on as a
 * {@link UserFacingException}, with its message as written.
 */
public final class ConsoleRefusals {

    public static final String TITLE = "Not allowed";

    /** Of what the caller may do, and the process is not in a state for. */
    public static final String NOT_NOW = "Not possible now";

    private ConsoleRefusals() {
    }

    /** Runs {@code check}; a refusal it throws reaches the user as a "Not allowed" message. */
    public static void shown(Runnable check) {
        try {
            check.run();
        } catch (FlowAuthorizationDeniedException e) {
            throw new UserFacingException(TITLE, e.getMessage(), e);
        }
    }

    /** {@link #shown}, for a check of whether a command applies to the process: that refusal is told with its reason too. */
    public static void shownWhyNot(Runnable check) {
        try {
            shown(check);
        } catch (ProcessStateConflictException e) {
            throw new UserFacingException(NOT_NOW, e.getMessage(), e);
        }
    }

    /** Runs {@code action} and returns what it returns; a refusal it throws reaches the user as a "Not allowed" message. */
    public static <T> T shownResult(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (FlowAuthorizationDeniedException e) {
            throw new UserFacingException(TITLE, e.getMessage(), e);
        }
    }
}
