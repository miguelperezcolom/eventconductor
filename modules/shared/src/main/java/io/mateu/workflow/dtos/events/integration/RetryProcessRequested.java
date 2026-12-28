package io.mateu.workflow.dtos.events.integration;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.ddd.DomainEvent;

/**
 * An operator asked to RetryProcess — from the UI, the REST API or an MCP tool.
 *
 * <p>Published rather than executed in place: the request arrives at whichever pod took the call,
 * which is not the one that owns the process. Keyed by the process, it is handled by the pod that
 * does, so an operator action goes through the same single writer as everything else instead of
 * being the one path that needs a lock to be safe.
 *
 * @param caller who asked, as the door that took the request identified them: what picking the process up does to the
 *               process that started it is allowed to them, or not. Null when nobody was identified.
 */
public record RetryProcessRequested(String processId,
        @JsonInclude(JsonInclude.Include.NON_NULL) AuthorizationContext caller) implements DomainEvent {

    @JsonCreator
    public RetryProcessRequested {
    }

    /** Asked by nobody in particular. */
    public RetryProcessRequested(String processId) {
        this(processId, null);
    }

    @Override
    public String partitionKey() {
        return processId;
    }
}
