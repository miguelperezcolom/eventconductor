package io.mateu.workflow.application.usecases.process.restart;

import io.mateu.workflow.security.AuthorizationContext;

public record RestartProcessCommand(String processId, AuthorizationContext caller) {

    /** Asked by nobody in particular. */
    public RestartProcessCommand(String processId) {
        this(processId, null);
    }
}
