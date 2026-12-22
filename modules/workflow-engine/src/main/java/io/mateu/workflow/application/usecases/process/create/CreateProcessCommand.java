package io.mateu.workflow.application.usecases.process.create;

import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.dtos.TraceContext;
import io.mateu.workflow.security.AuthorizationContext;

import java.util.List;

public record CreateProcessCommand(
        String processId,
        String workflowDefinitionId,
        String businessKey,
        List<Variable> variables,
        /** Id of the parent PROCESS step execution that spawned this process; null for top-level processes. */
        String parentStepExecutionId,
        /**
         * Who asked, for the definition's {@code requiredScopes}/{@code requiredRoles} to be checked
         * against. {@link AuthorizationContext#SYSTEM} for anything the engine starts for itself —
         * cron, a PROCESS step — and {@code null} for a caller nothing could identify, which is
         * denied the moment the definition requires anything.
         */
        AuthorizationContext caller,
        /**
         * The caller's W3C trace context, for the process to join rather than start a trace of its
         * own; null when the caller sent none. See {@code ProcessTrace}.
         */
        TraceContext traceContext,
        /**
         * CONTINUE_AS_NEW only: the run this one continues — it holds the key, and hands it over whatever
         * the definition's businessKeyPolicy says. Null for every other creation.
         */
        String continuedFromProcessId,
        /**
         * CONTINUE_AS_NEW with version {@code same}: the definition snapshot the new run starts from (the one
         * the previous run ran), instead of the definition as it is now. Null: the current definition.
         */
        io.mateu.workflow.domain.aggregates.WorkflowDefinition definition,
        boolean testRun,
        String testRunRequestDigest,
        /** Only with the engine as the caller: who it runs for (a verified event authcontext). */
        io.mateu.workflow.security.Initiator onBehalfOf
) {

    public CreateProcessCommand(String processId, String workflowDefinitionId, String businessKey,
                                List<Variable> variables, String parentStepExecutionId,
                                AuthorizationContext caller, TraceContext traceContext,
                                String continuedFromProcessId,
                                io.mateu.workflow.domain.aggregates.WorkflowDefinition definition,
                                boolean testRun, String testRunRequestDigest) {
        this(processId, workflowDefinitionId, businessKey, variables, parentStepExecutionId, caller, traceContext,
                continuedFromProcessId, definition, testRun, testRunRequestDigest, null);
    }

    /** This command, started by the engine on behalf of {@code initiator}. */
    public CreateProcessCommand withOnBehalfOf(io.mateu.workflow.security.Initiator initiator) {
        return new CreateProcessCommand(processId, workflowDefinitionId, businessKey, variables, parentStepExecutionId,
                caller, traceContext, continuedFromProcessId, definition, testRun, testRunRequestDigest, initiator);
    }

    public CreateProcessCommand(String processId, String workflowDefinitionId, String businessKey,
                                List<Variable> variables, String parentStepExecutionId,
                                AuthorizationContext caller, TraceContext traceContext,
                                String continuedFromProcessId,
                                io.mateu.workflow.domain.aggregates.WorkflowDefinition definition) {
        this(processId, workflowDefinitionId, businessKey, variables, parentStepExecutionId, caller,
                traceContext, continuedFromProcessId, definition, false, null);
    }

    public CreateProcessCommand(String processId, String workflowDefinitionId, String businessKey,
                                List<Variable> variables, String parentStepExecutionId,
                                AuthorizationContext caller, TraceContext traceContext) {
        this(processId, workflowDefinitionId, businessKey, variables, parentStepExecutionId, caller, traceContext,
                null, null);
    }

    /** The shape before trace propagation: a creation that joins no caller's trace. */
    public CreateProcessCommand(String processId, String workflowDefinitionId, String businessKey,
                                List<Variable> variables, String parentStepExecutionId,
                                AuthorizationContext caller) {
        this(processId, workflowDefinitionId, businessKey, variables, parentStepExecutionId, caller, null);
    }

    /** The shape before flow authorization existed: a creation that names nobody. */
    public CreateProcessCommand(String processId, String workflowDefinitionId, String businessKey,
                                List<Variable> variables, String parentStepExecutionId) {
        this(processId, workflowDefinitionId, businessKey, variables, parentStepExecutionId, null, null);
    }
}
