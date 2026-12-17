package io.mateu.workflow.worker.remote;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;

import java.util.List;

/**
 * A task the engine leased to this worker, as every remote transport delivers it: what to run, which
 * attempt it is (echoed on the reply, so a late answer to an abandoned attempt never reaches the process)
 * and the lease that keeps it ours.
 *
 * @param id                   the task (the step execution); stable across redeliveries and retries
 * @param topic                the step topic it was queued on
 * @param variables            the process variables as the engine holds them: strings, a structured
 *                             value as its JSON text
 * @param attempt              which dispatch of the step this is; null when the engine sent none
 * @param delivery             how many times it was handed out; more than 1 means a redelivery
 * @param leaseToken           what the transport presents to extend the lease
 * @param deadline             when the lease expires (ISO-8601), as the engine said; informational
 * @param initiator            who the process runs for, as the engine sent it; null when it has none
 */
public record RemoteTask(
        String id,
        String processId,
        String workflowDefinitionId,
        String stepId,
        String taskId,
        String topic,
        List<Variable> variables,
        Integer attempt,
        int delivery,
        String leaseToken,
        String deadline,
        io.mateu.workflow.security.Initiator initiator,
        /* The engine's signature over the task, checked by the dispatcher (TaskAssertionVerifier); null: none. */
        String assertion,
        /* The engine's initiator token, for TaskContext.tokenFor (direct token exchange); null: none. */
        String initiatorToken) {

    /** The shape before initiator tokens: none. */
    public RemoteTask(String id, String processId, String workflowDefinitionId, String stepId, String taskId,
                      String topic, List<Variable> variables, Integer attempt, int delivery, String leaseToken,
                      String deadline, io.mateu.workflow.security.Initiator initiator, String assertion) {
        this(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt, delivery, leaseToken,
                deadline, initiator, assertion, null);
    }

    /** The shape before task assertions: none. */
    public RemoteTask(String id, String processId, String workflowDefinitionId, String stepId, String taskId,
                      String topic, List<Variable> variables, Integer attempt, int delivery, String leaseToken,
                      String deadline, io.mateu.workflow.security.Initiator initiator) {
        this(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt, delivery, leaseToken,
                deadline, initiator, null, null);
    }

    public RemoteTask {
        variables = variables == null ? List.of() : List.copyOf(variables);
    }

    /** The shape before initiators: none. */
    public RemoteTask(String id, String processId, String workflowDefinitionId, String stepId, String taskId,
                      String topic, List<Variable> variables, Integer attempt, int delivery, String leaseToken,
                      String deadline) {
        this(id, processId, workflowDefinitionId, stepId, taskId, topic, variables, attempt, delivery, leaseToken,
                deadline, null);
    }

    /** The task as the shared {@code TaskDispatcher} takes it — the same record every transport hands over. */
    public TaskExecutionRequested toRequested() {
        return new TaskExecutionRequested(id, processId, workflowDefinitionId, stepId, taskId, variables, attempt)
                .withInitiator(initiator).withAssertion(assertion).withInitiatorToken(initiatorToken);
    }

    /** For logs: the step and the task id, plus the delivery when it is a redelivery. */
    public String describe() {
        var what = (taskId == null || taskId.isBlank() ? stepId : taskId) + " (" + id + ")";
        return delivery > 1 ? what + " [delivery " + delivery + "]" : what;
    }
}
