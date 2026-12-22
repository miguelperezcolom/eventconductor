package io.mateu.workflow.application.usecases.createtask;

import io.mateu.workflow.domain.Variable;

import java.util.List;

public record CreateTaskCommand(
        String stepExecutionId,
        String processId,
        String workflowDefinitionId,
        String stepId,
        String formId,
        List<Variable> variables,
        /** The namespace of the process; null for none. */
        String namespace,
        /** Which dispatch of the step asks for the task; null when the engine did not say. */
        Integer attempt
) {

    /** The shape before a task knew its attempt. */
    public CreateTaskCommand(String stepExecutionId, String processId, String workflowDefinitionId, String stepId,
                             String formId, List<Variable> variables, String namespace) {
        this(stepExecutionId, processId, workflowDefinitionId, stepId, formId, variables, namespace, null);
    }

    /** The shape before namespaces: none. */
    public CreateTaskCommand(String stepExecutionId, String processId, String workflowDefinitionId, String stepId,
                             String formId, List<Variable> variables) {
        this(stepExecutionId, processId, workflowDefinitionId, stepId, formId, variables, null);
    }
}
