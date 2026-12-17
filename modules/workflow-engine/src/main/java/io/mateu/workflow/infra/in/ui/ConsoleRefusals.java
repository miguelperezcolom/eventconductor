package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.UserFacingException;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;

/**
 * A refusal the console shows as what it is. Mateu treats any exception it is not told is meant for the user as a
 * bug: "Something went wrong" with a reference id. A {@link FlowAuthorizationDeniedException} is not a bug — it names
 * the grant the caller lacks (a role, a scope, a namespace) — so the console hands it on as a
 * {@link UserFacingException}, with its message as written.
 */
public final class ConsoleRefusals {

    public static final String TITLE = "Not allowed";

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
}
