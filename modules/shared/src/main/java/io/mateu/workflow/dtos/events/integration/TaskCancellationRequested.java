package io.mateu.workflow.dtos.events.integration;

import io.mateu.workflow.ddd.DomainEvent;

/**
 * The engine tells a worker to stop a task. {@code attempt} is the dispatch being cancelled: the
 * {@code attempt} of the {@link TaskExecutionRequested} it answers. A retry dispatches the same step
 * execution again with a higher attempt, and that one is not cancelled by this. Optional on the wire:
 * absent (an older engine) means every attempt, as it always did.
 */
public record TaskCancellationRequested(String taskId,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String invocationId,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Integer attempt) implements DomainEvent {
    public TaskCancellationRequested(String taskId) { this(taskId, null, null); }

    public TaskCancellationRequested(String taskId, String invocationId) { this(taskId, invocationId, null); }
}
