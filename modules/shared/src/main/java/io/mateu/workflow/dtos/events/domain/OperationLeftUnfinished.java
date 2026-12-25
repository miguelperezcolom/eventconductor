package io.mateu.workflow.dtos.events.domain;

import io.mateu.workflow.ddd.DomainEvent;

/**
 * An operation on a process (a cancel, a retry, a restart, a resume…) stored the process and did not get to say that
 * it did the rest. Only a store without transactions stages it, in the same write as the process, and takes it back
 * when the operation ends: it is delivered when the operation was cut short, to finish it.
 *
 * @param operationId identifies the operation, so ending it takes back its own event and no other's
 * @param cancel whether the operation was a cancel, whose steps may still have to be stopped
 */
public record OperationLeftUnfinished(String operationId, String processId, boolean cancel) implements DomainEvent {

    @Override
    public String partitionKey() {
        return processId;
    }
}
