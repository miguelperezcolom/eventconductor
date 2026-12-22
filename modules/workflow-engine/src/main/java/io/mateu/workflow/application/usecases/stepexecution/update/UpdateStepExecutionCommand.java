package io.mateu.workflow.application.usecases.stepexecution.update;

import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;

import java.util.List;

/**
 * @param nonRetryable a failure the worker declared final: the engine does not spend the step's
 *                     retries on it
 * @param attempt      which dispatch of the step the report is about (echoed from the task), or
 *                     null when the reporter did not say — then it is applied unchecked. A report
 *                     for any other attempt than the step's current one is a late reply from an
 *                     attempt that was abandoned (restart, retry after a timeout) and is dropped.
 * @param workerId     on a RUNNING report, who holds the task (an HTTP worker's activation names it);
 *                     recorded on the step execution. Null leaves the holder as it was.
 */
public record UpdateStepExecutionCommand(
        String stepId,
        List<Variable> variables,
        String log,
        StepExecutionStatus status,
        boolean nonRetryable,
        Integer attempt,
        String invocationId,
        boolean reviewResolved,
        Long stateSequence,
        String workerId,
        /** The person who did the work ({@code user:<subject>}, a human task), recorded on the step; null otherwise. */
        String actor
) {

    /** The shape before the acting person was named. */
    public UpdateStepExecutionCommand(String stepId, List<Variable> variables, String log, StepExecutionStatus status,
                                      boolean nonRetryable, Integer attempt, String invocationId,
                                      boolean reviewResolved, Long stateSequence, String workerId) {
        this(stepId, variables, log, status, nonRetryable, attempt, invocationId, reviewResolved, stateSequence,
                workerId, null);
    }

    /** The shape before the worker was named (2.49). */
    public UpdateStepExecutionCommand(String stepId, List<Variable> variables, String log, StepExecutionStatus status,
                                      boolean nonRetryable, Integer attempt, String invocationId,
                                      boolean reviewResolved, Long stateSequence) {
        this(stepId, variables, log, status, nonRetryable, attempt, invocationId, reviewResolved, stateSequence, null);
    }

    public UpdateStepExecutionCommand(String stepId, List<Variable> variables, String log, StepExecutionStatus status,
                                      boolean nonRetryable, Integer attempt) {
        this(stepId, variables, log, status, nonRetryable, attempt, null, false, null);
    }

    public UpdateStepExecutionCommand(String stepId, List<Variable> variables, String log, StepExecutionStatus status,
                                      boolean nonRetryable, String invocationId, boolean reviewResolved, Long stateSequence) {
        this(stepId, variables, log, status, nonRetryable, null, invocationId, reviewResolved, stateSequence);
    }

    public UpdateStepExecutionCommand(String stepId, List<Variable> variables, String log, StepExecutionStatus status,
                                      boolean nonRetryable, String invocationId, boolean reviewResolved) {
        this(stepId, variables, log, status, nonRetryable, null, invocationId, reviewResolved, null);
    }

    public UpdateStepExecutionCommand(String stepId, List<Variable> variables, String log, StepExecutionStatus status,
                                      boolean nonRetryable) {
        this(stepId, variables, log, status, nonRetryable, null);
    }

    public UpdateStepExecutionCommand(String stepId, List<Variable> variables, String log, StepExecutionStatus status) {
        this(stepId, variables, log, status, false, null);
    }
}
