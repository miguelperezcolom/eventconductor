package io.mateu.workflow.dtos.events.integration;

import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.Variable;

import java.util.List;

/**
 * A task the engine hands to a worker.
 *
 * @param attempt which dispatch of the step execution this is. The step execution id stays the
 *                same when a step runs again — a process restarted from the top, a step retried
 *                after a timeout — so the id alone cannot tell the reply of the attempt that is
 *                running from a late reply of one that was abandoned. A worker echoes it back on
 *                its {@link TaskStatusChanged} ({@code WorkerReply} does) and the engine drops a
 *                reply whose attempt is not the current one. Appended to the record and optional:
 *                null on a task an older engine sent, and a worker that does not echo it is
 *                answered as before, without the check.
 * @param priority the step's {@code priority} (0–100, 2.33) when it declares one; null means the default, 50,
 *                and is left off the wire. Honoured by the HTTP worker queue and the embedded pool; a Kafka
 *                topic keeps its own order, so a Kafka worker may read it but nothing reorders the topic.
 * @param invocationId AGENT steps only (2.34): the durable id of the agent invocation this task starts; the
 *                runtime echoes it on its replies. Null, and left off the wire, for every other step.
 */
public record TaskExecutionRequested(
        String taskExecutionId,
        String processId,
        String workflowDefinitionId,
        String stepId,
        String taskId,
        List<Variable> variables,
        Integer attempt,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Integer priority,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String invocationId,
        /** The namespace of the process the task belongs to, or null for none: a human task is listed and seen by it. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String namespace,
        /**
         * Who the process runs for (see {@link io.mateu.workflow.security.Initiator}): stamped on every task the
         * engine dispatches, from the process. Null, and left off the wire, for a process with none — one created
         * before initiators were kept, or by a caller nobody identified. An identity, never a token.
         */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        io.mateu.workflow.security.Initiator initiator,
        /**
         * The engine's signature over this task ({@link io.mateu.workflow.security.signing.TaskAssertion}): a worker
         * checks it to know the task is one the engine dispatched, for it, unchanged. Null when assertions are off.
         */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String assertion,
        /**
         * The engine's signed statement of who the process runs for, for a worker to exchange for a token on their
         * behalf ({@link io.mateu.workflow.security.signing.InitiatorToken}); only for a user initiator and only with
         * {@code workflow.security.initiator-tokens.enabled}. Null otherwise.
         */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String initiatorToken) implements DomainEvent {

    /** The shape before initiator tokens: none. */
    public TaskExecutionRequested(String taskExecutionId, String processId, String workflowDefinitionId,
                                  String stepId, String taskId, List<Variable> variables, Integer attempt,
                                  Integer priority, String invocationId, String namespace,
                                  io.mateu.workflow.security.Initiator initiator, String assertion) {
        this(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables, attempt, priority,
                invocationId, namespace, initiator, assertion, null);
    }

    /** This task with the engine's initiator token. */
    public TaskExecutionRequested withInitiatorToken(String initiatorToken) {
        return new TaskExecutionRequested(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables,
                attempt, priority, invocationId, namespace, initiator, assertion, initiatorToken);
    }

    /** The shape before task assertions: none. */
    public TaskExecutionRequested(String taskExecutionId, String processId, String workflowDefinitionId,
                                  String stepId, String taskId, List<Variable> variables, Integer attempt,
                                  Integer priority, String invocationId, String namespace,
                                  io.mateu.workflow.security.Initiator initiator) {
        this(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables, attempt, priority,
                invocationId, namespace, initiator, null);
    }

    /** This task, signed by the engine with {@code assertion}. */
    public TaskExecutionRequested withAssertion(String assertion) {
        return new TaskExecutionRequested(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables,
                attempt, priority, invocationId, namespace, initiator, assertion, initiatorToken);
    }

    /** The shape before initiators: none. */
    public TaskExecutionRequested(String taskExecutionId, String processId, String workflowDefinitionId,
                                  String stepId, String taskId, List<Variable> variables, Integer attempt,
                                  Integer priority, String invocationId, String namespace) {
        this(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables, attempt, priority,
                invocationId, namespace, null);
    }

    /** This task, run for {@code initiator}. */
    public TaskExecutionRequested withInitiator(io.mateu.workflow.security.Initiator initiator) {
        return new TaskExecutionRequested(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables,
                attempt, priority, invocationId, namespace, initiator, null);
    }

    /** The shape before namespaces: none. */
    public TaskExecutionRequested(String taskExecutionId, String processId, String workflowDefinitionId,
                                  String stepId, String taskId, List<Variable> variables, Integer attempt,
                                  Integer priority, String invocationId) {
        this(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables, attempt, priority,
                invocationId, null);
    }

    /** This task in {@code namespace}. */
    public TaskExecutionRequested withNamespace(String namespace) {
        return new TaskExecutionRequested(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables,
                attempt, priority, invocationId, namespace, initiator, assertion, initiatorToken);
    }

    /** The shape before the attempt was carried: a task with no attempt is answered unchecked. */
    public TaskExecutionRequested(String taskExecutionId, String processId, String workflowDefinitionId,
                                  String stepId, String taskId, List<Variable> variables) {
        this(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables, null, null);
    }

    /** The shape before task priority (2.33): the default priority. */
    public TaskExecutionRequested(String taskExecutionId, String processId, String workflowDefinitionId,
                                  String stepId, String taskId, List<Variable> variables, Integer attempt) {
        this(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables, attempt, null);
    }

    /** The priority it is served with: the step's declared one (0–100), or 50. */
    public int effectivePriority() {
        return priority == null ? 50 : Math.max(0, Math.min(100, priority));
    }

    /** The shape before AGENT invocations (2.34): no invocation id. */
    public TaskExecutionRequested(String taskExecutionId, String processId, String workflowDefinitionId,
                                  String stepId, String taskId, List<Variable> variables, Integer attempt,
                                  Integer priority) {
        this(taskExecutionId, processId, workflowDefinitionId, stepId, taskId, variables, attempt, priority, null);
    }

    @Override
    public String partitionKey() {
        return processId;
    }
}
