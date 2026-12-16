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
        String namespace
) {

    /** The shape before namespaces: none. */
    public CreateTaskCommand(String stepExecutionId, String processId, String workflowDefinitionId, String stepId,
                             String formId, List<Variable> variables) {
        this(stepExecutionId, processId, workflowDefinitionId, stepId, formId, variables, null);
    }
}
