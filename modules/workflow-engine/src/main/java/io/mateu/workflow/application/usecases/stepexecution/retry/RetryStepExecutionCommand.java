package io.mateu.workflow.application.usecases.stepexecution.retry;

import io.mateu.workflow.security.AuthorizationContext;

public record RetryStepExecutionCommand(
        String stepExecutionId, AuthorizationContext caller) {

    /** Asked by nobody in particular. */
    public RetryStepExecutionCommand(String stepExecutionId) {
        this(stepExecutionId, null);
    }
}
