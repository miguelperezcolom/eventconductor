package io.mateu.workflow.integration.specs;

import io.mateu.workflow.analysis.SpecTriggerRules;
import io.mateu.workflow.application.out.WorkflowDefinitionExpander;
import io.mateu.workflow.domain.aggregates.EventTrigger;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;

/**
 * Expands every trigger that names an OpenAPI operation when the definition is imported:
 * <pre>
 *   triggers:
 *     - id: book
 *       openapi: specs/bookings.yaml
 *       operationId: createBooking
 *       businessKey: "booking-${body.reference}"
 *       variables: { hotel: "${path.hotel}", guest: "${body.guest}" }
 * </pre>
 * The document is found as for an HTTP_CALL step ({@link SpecResolver}); the trigger gains {@code api}, the
 * operation's contract ({@link OpenApiOperations}), and {@code openapiSha256}, the document's hash. Serving it is
 * {@code OpenApiTriggerController}'s, and only when {@code workflow.openapi-triggers.enabled}.
 */
public class OpenApiTriggerExpander implements WorkflowDefinitionExpander {

    private final SpecResolver specs;

    public OpenApiTriggerExpander(SpecResolver specs) {
        this.specs = specs;
    }

    @Override
    public WorkflowDefinition expand(WorkflowDefinition definition) {
        if (definition == null || definition.triggers() == null
                || definition.triggers().stream().noneMatch(t -> t != null && t.servesOpenApi() && t.api() == null)) {
            return definition;
        }
        var expanded = new ArrayList<EventTrigger>();
        for (int i = 0; i < definition.triggers().size(); i++) {
            var trigger = definition.triggers().get(i);
            if (trigger == null || !trigger.servesOpenApi() || trigger.api() != null) {
                expanded.add(trigger);
                continue;
            }
            var where = "Trigger " + (trigger.id() == null ? "#" + i : "'" + trigger.id() + "'") + " of workflow '" + definition.id() + "'";
            var asMap = new LinkedHashMap<String, Object>();
            asMap.put("id", trigger.id());
            asMap.put("openapi", trigger.openapi());
            asMap.put("operationId", trigger.operationId());
            asMap.put("destination", trigger.destination());
            asMap.put("type", trigger.type());
            asMap.put("poll", trigger.poll());
            asMap.put("filter", trigger.filter());
            var problems = SpecTriggerRules.openApiViolations(asMap, where, true);
            if (!problems.isEmpty()) {
                throw new IllegalStateException(String.join("; ", problems) + ".");
            }
            var resolved = specs.resolve(trigger.openapi(), "OpenAPI", where);
            var contract = OpenApiOperations.contract(resolved.document(), trigger.operationId(), where);
            expanded.add(trigger.withApi(resolved.sha256(), contract));
        }
        return definition.withTriggers(expanded);
    }
}
