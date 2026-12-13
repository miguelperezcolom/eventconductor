package io.mateu.workflow.runner;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.services.EmbeddedProcessDefinitions;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The steps of the definitions a run imported — inline PROCESS bodies included — found from what a step execution or
 * a task says about itself: its process and step id. (Their own definition id is not always filled in: the
 * process's is the one to go by.)
 */
final class Steps {

    private final WorkflowDefinitionRepository definitions;
    private final ProcessRepository processes;
    private final Map<String, Optional<Step>> cache = new ConcurrentHashMap<>();
    private final Map<String, String> definitionOfProcess = new ConcurrentHashMap<>();

    Steps(WorkflowDefinitionRepository definitions, ProcessRepository processes) {
        this.definitions = definitions;
        this.processes = processes;
    }

    /** The step {@code stepId} of process {@code processId}; {@code definitionId} when the caller knows it, else null. */
    Optional<Step> find(String processId, String definitionId, String stepId) {
        var definition = definitionId != null ? definitionId : definitionOf(processId);
        if (definition == null || stepId == null) {
            return Optional.empty();
        }
        return cache.computeIfAbsent(definition + '\u0000' + stepId, key -> lookup(definition, stepId));
    }

    private String definitionOf(String processId) {
        if (processId == null) {
            return null;
        }
        var known = definitionOfProcess.get(processId);
        if (known != null) {
            return known;
        }
        var found = processes.findById(processId).map(Process::getWorkflowDefinitionId).orElse(null);
        if (found != null) {
            definitionOfProcess.put(processId, found);
        }
        return found;
    }

    private Optional<Step> lookup(String definitionId, String stepId) {
        try {
            return definitions.findById(definitionId)
                    .or(() -> EmbeddedProcessDefinitions.withEmbedded(definitions.findAll()).stream()
                            .filter(definition -> definitionId.equals(definition.id())).findFirst())
                    .flatMap(definition -> definition.steps() == null ? Optional.empty()
                            : definition.steps().stream().filter(step -> stepId.equals(step.id())).findFirst());
        } catch (RuntimeException unreadable) {
            return Optional.empty();
        }
    }

    /**
     * How a step execution's step is named: from its definition, or — when its process is not stored yet (the engine
     * creates a process's executions before it saves it) — from the step as the execution carries it.
     */
    String label(io.mateu.workflow.domain.aggregates.StepExecution execution) {
        var found = find(execution.getProcessId(), execution.getWorkflowDefinitionId(), execution.getStepId());
        if (found.isEmpty() && execution.getStepJson() != null) {
            try {
                var step = Json.JSON.readTree(execution.getStepJson());
                var name = step.path("name").asText("");
                var type = step.path("type").asText("");
                return "'" + (name.isBlank() ? execution.getStepId() : name) + "'" + (type.isBlank() ? "" : " (" + type + ")");
            } catch (java.io.IOException | RuntimeException unreadable) {
                // its id, below
            }
        }
        return label(execution.getProcessId(), execution.getWorkflowDefinitionId(), execution.getStepId());
    }

    /** How a step is named on the console: {@code 'Name' (TYPE)}, or its id when it has no definition. */
    String label(String processId, String definitionId, String stepId) {
        return find(processId, definitionId, stepId)
                .map(step -> "'" + (step.name() == null || step.name().isBlank() ? step.id() : step.name()) + "'"
                        + (step.type() == null ? "" : " (" + step.type() + ")"))
                .orElse("'" + stepId + "'");
    }
}
