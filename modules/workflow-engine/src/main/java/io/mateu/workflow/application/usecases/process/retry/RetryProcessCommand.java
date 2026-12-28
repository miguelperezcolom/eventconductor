package io.mateu.workflow.application.usecases.process.retry;

import io.mateu.workflow.security.AuthorizationContext;

public record RetryProcessCommand(
        String processId, AuthorizationContext caller) {

    /** Asked by nobody in particular. */
    public RetryProcessCommand(String processId) {
        this(processId, null);
    }
}
