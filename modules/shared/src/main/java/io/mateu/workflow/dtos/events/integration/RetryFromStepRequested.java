package io.mateu.workflow.dtos.events.integration;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.ddd.DomainEvent;

/**
 * An operator asked to run a process again from one of its steps: that step and every step after it
 * go back to the state they were created in, and the flow runs from there. From the UI, the REST API
 * or an MCP tool.
 *
 * <p>Published rather than executed in place, like the other operator commands: carried out by the pod
 * that owns the process, under its lock.
 *
 * @param stepId      the step of the definition (not a step execution) to run again from
 * @param reason      why — mandatory for a manual operation, recorded in the process's audit trail
 * @param requestedBy who asked (the caller's subject at the door), or null when nobody was identified
 * @param caller who asked, as the door that took the request identified them: what picking the process up does to the
 *               process that started it is allowed to them, or not. Null when nobody was identified.
 */
public record RetryFromStepRequested(String processId, String stepId, String reason, String requestedBy,
        @JsonInclude(JsonInclude.Include.NON_NULL) AuthorizationContext caller) implements DomainEvent {

    @JsonCreator
    public RetryFromStepRequested {
    }

    /** Asked by nobody in particular. */
    public RetryFromStepRequested(String processId, String stepId, String reason, String requestedBy) {
        this(processId, stepId, reason, requestedBy, null);
    }

    @Override
    public String partitionKey() {
        return processId;
    }
}
