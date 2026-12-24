package io.mateu.workflow.dtos.events.integration;

import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.Variable;

import java.util.List;

/**
 * A worker reporting on the task it was given.
 *
 * @param processId echoed back from the {@link TaskExecutionRequested} the worker received, so
 *                  the reply can be routed to the pod that owns the process. Appended to the
 *                  record: a worker built against an older shared module leaves it null, and the
 *                  event then falls back to the unrouted behaviour rather than failing to
 *                  deserialize.
 * @param attempt   echoed back from {@link TaskExecutionRequested#attempt()}: which dispatch of the
 *                  step this reply is about, so a late reply from an abandoned attempt (a process
 *                  restarted, a step retried after a timeout) is not taken for the running one's.
 *                  Null from a worker that does not echo it, and such a reply is applied unchecked,
 *                  as before.
 * @param workerId  who is working on the task, on a {@link TaskStatus#RUNNING} report (2.49): the engine
 *                  records it on the step execution, where the console and the API show it. The HTTP
 *                  worker API sends it when a worker activates (leases) a task; null from a worker that
 *                  does not say, and then the step's holder is left as it was. Appended to the record
 *                  and left out of the JSON when null, so older readers and writers are unaffected.
 */
public record TaskStatusChanged(String taskExecutionId, TaskStatus status, List<Variable> variables,
                                String processId, boolean nonRetryable, Integer attempt,
                                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                String invocationId,
                                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                                boolean reviewResolved,
                                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                Long stateSequence,
                                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                String workerId,
                                /**
                                 * Who did the work, when that is a person rather than a worker: {@code user:<subject>}
                                 * for whoever completed a human task. Recorded on the step for audit. Null, and left
                                 * off the wire, for every report a worker sends.
                                 */
                                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                String actor) implements DomainEvent {

    /** The shape before the acting person was named: none. */
    public TaskStatusChanged(String taskExecutionId, TaskStatus status, List<Variable> variables,
                             String processId, boolean nonRetryable, Integer attempt, String invocationId,
                             boolean reviewResolved, Long stateSequence, String workerId) {
        this(taskExecutionId, status, variables, processId, nonRetryable, attempt, invocationId, reviewResolved,
                stateSequence, workerId, null);
    }

    /** This report, naming the person who did the work. */
    /**
     * The {@code workerId} the forms engine answers a USER_TASK with: a person's answer through a form. The engine
     * takes such an answer only for a step that is a USER_TASK, so a forms engine can never answer any other step.
     */
    public static final String FORMS_ENGINE = "eventconductor-forms";

    /** The same answer, marked as the forms engine's ({@link #FORMS_ENGINE}). */
    public TaskStatusChanged fromFormsEngine() {
        return new TaskStatusChanged(taskExecutionId, status, variables, processId, nonRetryable, attempt, invocationId,
                reviewResolved, stateSequence, FORMS_ENGINE, actor);
    }

    public TaskStatusChanged withActor(String actor) {
        return new TaskStatusChanged(taskExecutionId, status, variables, processId, nonRetryable, attempt, invocationId,
                reviewResolved, stateSequence, workerId, actor);
    }

    /** The shape before the worker was named (2.49): no holder recorded. */
    public TaskStatusChanged(String taskExecutionId, TaskStatus status, List<Variable> variables,
                             String processId, boolean nonRetryable, Integer attempt, String invocationId,
                             boolean reviewResolved, Long stateSequence) {
        this(taskExecutionId, status, variables, processId, nonRetryable, attempt, invocationId, reviewResolved,
                stateSequence, null);
    }

    /** A worker's RUNNING report for the given dispatch, naming who holds the task. */
    public static TaskStatusChanged running(String taskExecutionId, String processId, Integer attempt, String workerId) {
        return new TaskStatusChanged(taskExecutionId, TaskStatus.RUNNING, List.of(), processId, false, attempt, null,
                false, null, workerId);
    }

    /** The shape before the attempt was echoed: the reply is applied without the attempt check. */
    public TaskStatusChanged(String taskExecutionId, TaskStatus status, List<Variable> variables,
                             String processId, boolean nonRetryable) {
        this(taskExecutionId, status, variables, processId, nonRetryable, null);
    }

    /**
     * The shape before a worker could declare a failure final ({@code nonRetryable}: the engine does
     * not spend the step's retries on it — see {@code FailureMarkers}). Older workers' replies read
     * as retryable.
     */
    public TaskStatusChanged(String taskExecutionId, TaskStatus status, List<Variable> variables,
                             String processId) {
        this(taskExecutionId, status, variables, processId, false, null);
    }

    /**
     * For workers that do not know the process — a third-party worker built against an older
     * shared module, or one that only kept the task id. The event then carries no key and is
     * handled by whichever pod receives it, exactly as before ownership existed.
     */
    public TaskStatusChanged(String taskExecutionId, TaskStatus status, List<Variable> variables) {
        this(taskExecutionId, status, variables, null, false, null);
    }

    public TaskStatusChanged(String taskExecutionId, TaskStatus status, List<Variable> variables,
                             String processId, boolean nonRetryable, Integer attempt) {
        this(taskExecutionId, status, variables, processId, nonRetryable, attempt, null, false, null);
    }

    public TaskStatusChanged(String taskExecutionId, TaskStatus status, List<Variable> variables,
                             String processId, boolean nonRetryable, String invocationId,
                             boolean reviewResolved, Long stateSequence) {
        this(taskExecutionId, status, variables, processId, nonRetryable, null, invocationId, reviewResolved, stateSequence);
    }

    public TaskStatusChanged(String taskExecutionId, TaskStatus status, List<Variable> variables,
                             String processId, boolean nonRetryable, String invocationId, boolean reviewResolved) {
        this(taskExecutionId, status, variables, processId, nonRetryable, null, invocationId, reviewResolved, null);
    }

    @Override
    public String partitionKey() {
        return processId;
    }
}
