package io.mateu.workflow.application.usecases.process.operate;

import io.mateu.workflow.security.AuthorizationContext;

/**
 * @param stepId      the definition's step (not a step execution) to run the process again from
 * @param reason      why the operator did it, for the audit trail
 * @param requestedBy the operator, as identified at the door; null when nobody was
 * @param caller          the same, with what they are granted: whether the process that started this one goes on with it
 */
public record RetryFromStepCommand(String processId, String stepId, String reason, String requestedBy, AuthorizationContext caller) {

    /** Asked by nobody in particular. */
    public RetryFromStepCommand(String processId, String stepId, String reason, String requestedBy) {
        this(processId, stepId, reason, requestedBy, null);
    }
}
