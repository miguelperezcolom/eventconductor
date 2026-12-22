package io.mateu.workflow.application.usecases.process.inject;

/**
 * A DYNAMIC step's request to add steps to its running process.
 *
 * @param taskExecutionId the DYNAMIC step execution doing the injecting (and the idempotency key)
 * @param stepsJson       a JSON array of step objects, in the workflow-definition step schema
 * @param processId       the process the reply names, or null
 * @param attempt         which dispatch of the step the reply is about, or null when the worker did not say
 */
public record InjectStepsCommand(String taskExecutionId, String stepsJson, String processId, Integer attempt) {

    /** The shape before a reply was bound to its attempt. */
    public InjectStepsCommand(String taskExecutionId, String stepsJson) {
        this(taskExecutionId, stepsJson, null, null);
    }
}
