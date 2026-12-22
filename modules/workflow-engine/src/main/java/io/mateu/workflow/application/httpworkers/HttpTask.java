package io.mateu.workflow.application.httpworkers;

import io.mateu.workflow.dtos.Variable;

import java.time.LocalDateTime;
import java.util.List;

/**
 * A task held for a worker over HTTP: what the engine dispatched ({@code TaskExecutionRequested}),
 * plus the lease of whoever is working on it.
 *
 * @param id                   the step execution id — the task's identity across redeliveries
 * @param attempt              which dispatch of the step this is (the engine's {@code dispatchCount});
 *                             a reply must echo it
 * @param createdAt            when this dispatch was queued; tasks are handed out oldest first
 * @param leaseUntil           null while nobody holds it; a past instant is an expired lease, which
 *                             makes the task available again
 * @param workerId             who holds (or last held) the lease
 * @param leaseToken           identifies the current lease; a heartbeat must present it
 * @param deliveries           how many times it has been leased; above one it was redelivered
 * @param cancelled            the engine cancelled it while a worker held it; the next heartbeat says so
 */
public record HttpTask(
        String id,
        String processId,
        String workflowDefinitionId,
        String stepId,
        String taskId,
        String topic,
        List<Variable> variables,
        Integer attempt,
        LocalDateTime createdAt,
        LocalDateTime leaseUntil,
        String workerId,
        String leaseToken,
        int deliveries,
        boolean cancelled,
        /* 0–100, higher first (2.33): the step's priority, 50 when it declares none. */
        int priority,
        /*
         * Who the task's process runs for: not stored in the queue, filled in when the task is leased (see
         * HttpTaskService#claim), so every transport hands it over. Null when the process has none.
         */
        io.mateu.workflow.security.Initiator initiator,
        /* The engine's signature over the leased task (TaskAssertion): made at the lease, never stored. */
        String assertion,
        /* The engine's initiator token (InitiatorToken), when they are on: made at the lease, never stored. */
        String initiatorToken) {

    /** The shape before initiator tokens. */
    public HttpTask(String id, String processId, String workflowDefinitionId, String stepId, String taskId,
                    String topic, List<Variable> variables, Integer attempt, LocalDateTime createdAt,
                    LocalDateTime leaseUntil, String workerId, String leaseToken, int deliveries, boolean cancelled,
                    int priority, io.mateu.workflow.security.Initiator initiator, String assertion) {
        this(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt, createdAt, leaseUntil,
                workerId, leaseToken, deliveries, cancelled, priority, initiator, assertion, null);
    }

    /** This leased task as signed for its worker: the task as the worker receives it carries both. */
    public HttpTask signedAs(io.mateu.workflow.dtos.events.integration.TaskExecutionRequested signed) {
        return new HttpTask(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt, createdAt,
                leaseUntil, workerId, leaseToken, deliveries, cancelled, priority, initiator, signed.assertion(),
                signed.initiatorToken());
    }

    /** The shape before task assertions. */
    public HttpTask(String id, String processId, String workflowDefinitionId, String stepId, String taskId,
                    String topic, List<Variable> variables, Integer attempt, LocalDateTime createdAt,
                    LocalDateTime leaseUntil, String workerId, String leaseToken, int deliveries, boolean cancelled,
                    int priority, io.mateu.workflow.security.Initiator initiator) {
        this(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt, createdAt, leaseUntil,
                workerId, leaseToken, deliveries, cancelled, priority, initiator, null, null);
    }

    /** As the worker receives it: what the engine signs. */
    public io.mateu.workflow.dtos.events.integration.TaskExecutionRequested toRequested() {
        return new io.mateu.workflow.dtos.events.integration.TaskExecutionRequested(id, processId, workflowDefinitionId,
                stepId, taskId, variables, attempt).withInitiator(initiator);
    }

    /** This leased task, signed. */
    public HttpTask withAssertion(String assertion) {
        return new HttpTask(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt, createdAt,
                leaseUntil, workerId, leaseToken, deliveries, cancelled, priority, initiator, assertion, initiatorToken);
    }

    /** The shape before initiators: none. */
    public HttpTask(String id, String processId, String workflowDefinitionId, String stepId, String taskId,
                    String topic, List<Variable> variables, Integer attempt, LocalDateTime createdAt,
                    LocalDateTime leaseUntil, String workerId, String leaseToken, int deliveries, boolean cancelled,
                    int priority) {
        this(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt, createdAt, leaseUntil,
                workerId, leaseToken, deliveries, cancelled, priority, null);
    }

    /** This task, run for {@code initiator}. */
    public HttpTask withInitiator(io.mateu.workflow.security.Initiator initiator) {
        return new HttpTask(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt,
                createdAt, leaseUntil, workerId, leaseToken, deliveries, cancelled, priority, initiator);
    }

    public HttpTask {
        variables = variables == null ? List.of() : List.copyOf(variables);
    }

    /** The shape before task priority: the default priority, 50. */
    public HttpTask(String id, String processId, String workflowDefinitionId, String stepId, String taskId,
                    String topic, List<Variable> variables, Integer attempt, LocalDateTime createdAt,
                    LocalDateTime leaseUntil, String workerId, String leaseToken, int deliveries, boolean cancelled) {
        this(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt, createdAt, leaseUntil,
                workerId, leaseToken, deliveries, cancelled, 50);
    }

    /** The claim order: higher priority first, then oldest first. */
    public static final java.util.Comparator<HttpTask> CLAIM_ORDER =
            java.util.Comparator.comparingInt(HttpTask::priority).reversed().thenComparing(HttpTask::createdAt);

    /** A freshly dispatched task, not leased. */
    public static HttpTask queued(String id, String processId, String workflowDefinitionId, String stepId,
                                  String taskId, String topic, List<Variable> variables, Integer attempt,
                                  LocalDateTime createdAt) {
        return new HttpTask(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt,
                createdAt, null, null, null, 0, false, 50);
    }

    /** The same queued task with the given priority. */
    public HttpTask withPriority(int newPriority) {
        return new HttpTask(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt,
                createdAt, leaseUntil, workerId, leaseToken, deliveries, cancelled, newPriority);
    }

    /** The attempt as a number: a task from an engine that did not send one reads as 0. */
    public int attemptOrZero() {
        return attempt == null ? 0 : attempt;
    }

    public boolean leasedAt(LocalDateTime now) {
        return leaseUntil != null && leaseUntil.isAfter(now);
    }

    public HttpTask leased(String workerId, String leaseToken, LocalDateTime until) {
        return new HttpTask(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt,
                createdAt, until, workerId, leaseToken, deliveries + 1, cancelled, priority);
    }

    public HttpTask withLeaseUntil(LocalDateTime until) {
        return new HttpTask(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt,
                createdAt, until, workerId, leaseToken, deliveries, cancelled, priority);
    }

    public HttpTask markedCancelled() {
        return new HttpTask(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt,
                createdAt, leaseUntil, workerId, leaseToken, deliveries, true, priority);
    }
}
