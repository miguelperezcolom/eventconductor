package io.mateu.workflow.domain.services;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What a payload template sees — the same for a REPLY, a PUBLISH_EVENT and an HTTP_CALL: every
 * process variable by name; {@code process} ({@code id}, {@code businessKey},
 * {@code workflowDefinitionId}, {@code version}); {@code step} ({@code id}, {@code name},
 * {@code executionId}); {@code now} (ISO instant); and {@code businessKey} — inside an inline PROCESS
 * body, the business key of the process that owns the body (see {@link Process#templateBusinessKey()}).
 * A child started for one forEach item reads that item as structure. Plain maps, not the
 * aggregates: a template gets these values and nothing it could navigate from them.
 */
public final class TemplateContext {

    /** The names every template reads as the engine's own, whatever variable shares them. */
    public static final java.util.List<String> CANONICAL_NAMES = java.util.List.of("process", "step", "now", "businessKey");

    public static Map<String, Object> of(Process process, Step step, String stepExecutionId) {
        return of(process, step, stepExecutionId, null);
    }

    /**
     * The same, with a forEach iteration's scope laid over the variables — typed, so a template reads
     * {@code ${room.number}} off an item that is an object.
     */
    public static Map<String, Object> of(Process process, Step step, String stepExecutionId, Map<String, Object> scope) {
        var context = new HashMap<String, Object>();
        // Strings, except what came from a forEach iteration into a child process: structure there, as
        // in the iteration of any other step (see Process#structuredVariables).
        context.putAll(process.expressionVariables());
        if (scope != null) {
            context.putAll(scope);
        }
        var processInfo = new LinkedHashMap<String, Object>();
        processInfo.put("id", process.getId());
        processInfo.put("businessKey", process.getBusinessKey());
        processInfo.put("workflowDefinitionId", process.getWorkflowDefinitionId());
        processInfo.put("version", process.getWorkflowDefinitionVersion());
        context.put("process", processInfo);
        var stepInfo = new LinkedHashMap<String, Object>();
        stepInfo.put("id", step == null ? null : step.id());
        stepInfo.put("name", step == null ? null : step.name());
        stepInfo.put("executionId", stepExecutionId);
        context.put("step", stepInfo);
        context.put("now", EngineClock.instant().toString());
        // Last, so the canonical value wins over a variable of the same name. Inside an inline PROCESS
        // body, the key of the process that owns the body (process.businessKey stays the child's own).
        context.put("businessKey", process.templateBusinessKey());
        return context;
    }

    private TemplateContext() {
    }
}
