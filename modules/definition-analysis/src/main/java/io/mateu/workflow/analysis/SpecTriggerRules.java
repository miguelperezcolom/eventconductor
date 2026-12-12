package io.mateu.workflow.analysis;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The shape of a trigger that starts a process from an operation of an API document instead of a destination's
 * events: {@code openapi} + {@code operationId} (an HTTP endpoint the engine exposes) or {@code asyncapi} +
 * {@code operation} (the messages of a channel). The document itself is read on import; these are the rules that
 * hold without it, shared by the engine and the Maven plugin.
 */
public final class SpecTriggerRules {

    /** What an OpenAPI trigger cannot carry: the operation says where it comes from. */
    static final Set<String> OPENAPI_EXCLUSIVE = Set.of("destination", "type", "poll", "filter", "asyncapi", "operation");

    private SpecTriggerRules() {
    }

    /** Whether the trigger (as a map) names an OpenAPI operation. */
    public static boolean isOpenApi(Map<?, ?> trigger) {
        return trigger != null && trigger.get("openapi") != null;
    }

    /**
     * An OpenAPI trigger's problems. {@code sourceForm}: as written (the Maven plugin); otherwise as imported, when
     * the engine must have expanded it ({@code api} and {@code openapiSha256} set).
     */
    public static List<String> openApiViolations(Map<?, ?> trigger, String where, boolean sourceForm) {
        var problems = new ArrayList<String>();
        var prefix = where + ": ";
        var id = trigger.get("id");
        if (id == null || String.valueOf(id).isBlank()) {
            problems.add(prefix + "an OpenAPI trigger needs an id (it names the endpoint's trigger and its business keys)");
        } else if (!EventTriggerRules.isValidId(String.valueOf(id))) {
            problems.add(prefix + "'" + id + "' is not a valid trigger id");
        }
        if (!(trigger.get("openapi") instanceof String document) || document.isBlank()) {
            problems.add(prefix + "openapi must name the document (a path next to the workflow file, or an https URL)");
        }
        if (!(trigger.get("operationId") instanceof String operation) || operation.isBlank()) {
            problems.add(prefix + "an OpenAPI trigger needs the operationId of the operation that starts the process");
        }
        for (var field : OPENAPI_EXCLUSIVE) {
            if (trigger.get(field) != null) {
                problems.add(prefix + "'" + field + "' cannot be set on an OpenAPI trigger (the operation is the source)");
            }
        }
        if (!sourceForm && (trigger.get("api") == null || trigger.get("openapiSha256") == null)) {
            problems.add(prefix + "the OpenAPI trigger was not expanded on import (is integration-connectors on the engine's classpath?)");
        }
        return problems;
    }

    /** Whether the trigger (as a map) names an AsyncAPI operation. */
    public static boolean isAsyncApi(Map<?, ?> trigger) {
        return trigger != null && trigger.get("asyncapi") != null;
    }

    /**
     * An AsyncAPI trigger's problems as written: the document and its operation are named, and it neither polls nor
     * names an OpenAPI operation. Destination and type may be left to the document (they are filled in on import).
     */
    public static List<String> asyncApiViolations(Map<?, ?> trigger, String where) {
        var problems = new ArrayList<String>();
        var prefix = where + ": ";
        if (!(trigger.get("asyncapi") instanceof String document) || document.isBlank()) {
            problems.add(prefix + "asyncapi must name the document (a path next to the workflow file, or an https URL)");
        }
        if (!(trigger.get("operation") instanceof String operation) || operation.isBlank()) {
            problems.add(prefix + "an AsyncAPI trigger needs the operation whose messages start the process");
        }
        for (var field : List.of("poll", "openapi", "operationId")) {
            if (trigger.get(field) != null) problems.add(prefix + "'" + field + "' cannot be set on an AsyncAPI trigger");
        }
        var id = trigger.get("id");
        if (id != null && !EventTriggerRules.isValidId(String.valueOf(id))) {
            problems.add(prefix + "'" + id + "' is not a valid trigger id");
        }
        return problems;
    }

    /** An operationId without its document. */
    public static List<String> strayOperationId(Map<?, ?> trigger, String where) {
        return trigger.get("operationId") != null && trigger.get("openapi") == null
                ? List.of(where + ": operationId needs openapi (the document the operation is in)")
                : List.of();
    }
}
