package io.mateu.workflow.dtos.events.integration;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.ddd.DomainEvent;

/**
 * An operator asked to retry a single failed step.
 *
 * @param processId resolved where the request is taken, so the event can be routed to the pod
 *                  that owns the process — the step id alone does not say which partition that is.
 * @param caller who asked, as the door that took the request identified them: what picking the process up does to the
 *               process that started it is allowed to them, or not. Null when nobody was identified.
 */
public record RetryStepExecutionRequested(String stepExecutionId, String processId,
        @JsonInclude(JsonInclude.Include.NON_NULL) AuthorizationContext caller) implements DomainEvent {

    @JsonCreator
    public RetryStepExecutionRequested {
    }

    /** Asked by nobody in particular. */
    public RetryStepExecutionRequested(String stepExecutionId, String processId) {
        this(stepExecutionId, processId, null);
    }

    @Override
    public String partitionKey() {
        return processId;
    }
}
