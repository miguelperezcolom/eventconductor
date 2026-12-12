package io.mateu.workflow.integration.specs;

import io.mateu.workflow.application.out.WorkflowDefinitionExpander;
import io.mateu.workflow.domain.aggregates.AwaitReply;
import io.mateu.workflow.domain.aggregates.EventTrigger;
import io.mateu.workflow.domain.aggregates.EventWait;
import io.mateu.workflow.domain.aggregates.PublishEvent;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Expands everything that names an operation of an AsyncAPI document, when the definition is imported:
 * <ul>
 *   <li>a {@code PUBLISH_EVENT}'s {@code event: {asyncapi, operation, payload}}: destination, type and key (the
 *       payload's value where the message carries its correlation id) unless the step gives them; a literal
 *       {@code payload} is checked against the message's schema (required and unknown members, literal types).
 *       With an {@code awaitReply}, an AsyncAPI 3 operation's {@code reply} fills its {@code onEvent} (destination,
 *       type, correlation key), its {@code messageName} (the reply's type) and its {@code correlationExpression}
 *       (the variable the request's correlation id is rendered from);</li>
 *   <li>a {@code WAIT_FOR_MESSAGE}'s {@code onEvent: {asyncapi, operation}}: destination, type and the correlation
 *       key (where the message carries its correlation id);</li>
 *   <li>a trigger's {@code asyncapi}/{@code operation}: destination and type, the business key (the trigger's,
 *       else {@code <workflow>-<the correlation id>}) and the payload schema every event is checked against.</li>
 * </ul>
 * Each keeps {@code asyncapi} and {@code operation} and gains {@code asyncapiSha256}.
 */
public class AsyncApiResolver implements WorkflowDefinitionExpander {

    private static final Pattern WHOLE_VARIABLE = Pattern.compile("\\$\\{\\s*([A-Za-z_][A-Za-z0-9_.]*)\\s*}");

    private final SpecResolver specs;

    public AsyncApiResolver(SpecResolver specs) {
        this.specs = specs;
    }

    @Override
    public WorkflowDefinition expand(WorkflowDefinition definition) {
        if (definition == null) return null;
        var result = definition;
        if (definition.steps() != null && anyAsyncApi(definition.steps())) {
            result = result.withSteps(definition.steps().stream().map(step -> expandStep(definition, step)).toList());
        }
        if (definition.triggers() != null && definition.triggers().stream().anyMatch(t -> t != null && t.asyncapi() != null && t.asyncapiSha256() == null)) {
            var triggers = new ArrayList<EventTrigger>();
            for (int i = 0; i < definition.triggers().size(); i++) {
                triggers.add(expandTrigger(definition, definition.triggers().get(i), i));
            }
            result = result.withTriggers(triggers);
        }
        return result;
    }

    private static boolean anyAsyncApi(List<Step> steps) {
        return steps != null && steps.stream().anyMatch(s -> s != null && (s.event() != null && s.event().asyncapi() != null
                || s.onEvent() != null && s.onEvent().asyncapi() != null || anyAsyncApi(s.steps())));
    }

    private Step expandStep(WorkflowDefinition definition, Step original) {
        Step step = original.steps() == null || original.steps().isEmpty() ? original
                : original.withSteps(original.steps().stream().map(inner -> expandStep(definition, inner)).toList());
        var where = "Step '" + step.id() + "' in workflow '" + definition.id() + "'";
        if (step.event() != null && step.event().asyncapi() != null && step.event().asyncapiSha256() == null) {
            step = expandPublish(step, where);
        }
        if (step.onEvent() != null && step.onEvent().asyncapi() != null && step.onEvent().asyncapiSha256() == null) {
            step = step.withOnEvent(expandWait(step.onEvent(), where + " onEvent"));
        }
        return step;
    }

    private record Found(AsyncApiOperations.Operation operation, String sha256) {
    }

    private Found find(String document, String operation, String where) {
        if (operation == null || operation.isBlank()) {
            throw new IllegalStateException(where + " names an AsyncAPI document but no operation.");
        }
        var resolved = specs.resolve(document, "AsyncAPI", where);
        return new Found(AsyncApiOperations.operation(resolved.document(), operation, where), resolved.sha256());
    }

    private Step expandPublish(Step step, String where) {
        var event = step.event();
        var found = find(event.asyncapi(), event.operation(), where);
        var op = found.operation();
        var message = op.message();
        if (event.payload() != null && message.payloadSchema() != null) {
            var problems = new ArrayList<String>();
            payloadProblems(message.payloadSchema(), message.payloadSchema(), event.payload(), "event.payload", problems);
            if (!problems.isEmpty()) {
                throw new IllegalStateException(where + ": the payload does not fit message '" + message.type()
                        + "' of " + event.operation() + ": " + String.join("; ", problems) + ".");
            }
        }
        var key = event.key();
        String correlationVariable = null;
        if (message.correlation() != null && !message.correlation().header() && event.payload() instanceof Map<?, ?> payload) {
            var value = valueAt(payload, message.correlation().path());
            if (value instanceof String template) {
                if (key == null) key = template;
                var whole = WHOLE_VARIABLE.matcher(template.trim());
                if (whole.matches()) correlationVariable = whole.group(1);
            }
        }
        var destination = event.destination() != null ? event.destination() : op.destination();
        var type = event.type() != null ? event.type() : message.type();
        var expanded = step.withEvent(event.fromAsyncApi(destination, type, key, found.sha256()));
        var await = step.awaitReply();
        if (await != null && op.reply() != null) {
            var reply = op.reply();
            var wait = await.onEvent();
            var correlationKey = wait != null && wait.correlationKey() != null ? wait.correlationKey()
                    : reply.message().correlation() == null ? null : reply.message().correlation().eventTemplate();
            var onEvent = new EventWait(
                    wait != null && wait.destination() != null ? wait.destination() : reply.destination(),
                    wait != null && wait.type() != null ? wait.type() : reply.message().type(),
                    correlationKey, wait == null ? null : wait.filter(), wait == null ? null : wait.variables(),
                    event.asyncapi(), reply.id(), found.sha256());
            expanded = expanded.withAwaitReply(new AwaitReply(
                    await.messageName() != null ? await.messageName() : reply.message().type(),
                    await.correlationExpression() != null ? await.correlationExpression() : correlationVariable,
                    onEvent));
        }
        return expanded;
    }

    private EventWait expandWait(EventWait wait, String where) {
        var found = find(wait.asyncapi(), wait.operation(), where);
        var op = found.operation();
        var correlation = wait.correlationKey() != null ? wait.correlationKey()
                : op.message().correlation() == null ? null : op.message().correlation().eventTemplate();
        return wait.fromAsyncApi(wait.destination() != null ? wait.destination() : op.destination(),
                wait.type() != null ? wait.type() : op.message().type(), correlation, found.sha256());
    }

    private EventTrigger expandTrigger(WorkflowDefinition definition, EventTrigger trigger, int index) {
        if (trigger == null || trigger.asyncapi() == null || trigger.asyncapiSha256() != null) return trigger;
        var where = "Trigger " + (trigger.id() == null ? "#" + index : "'" + trigger.id() + "'") + " of workflow '" + definition.id() + "'";
        if (trigger.poll() != null || trigger.openapi() != null) {
            throw new IllegalStateException(where + ": an AsyncAPI trigger cannot also poll or name an OpenAPI operation.");
        }
        var found = find(trigger.asyncapi(), trigger.operation(), where);
        var op = found.operation();
        var businessKey = trigger.businessKey();
        if (businessKey == null && op.message().correlation() != null) {
            businessKey = definition.id() + "-" + op.message().correlation().eventTemplate();
        }
        return trigger.fromAsyncApi(trigger.destination() != null ? trigger.destination() : op.destination(),
                trigger.type() != null ? trigger.type() : op.message().type(), businessKey, found.sha256(),
                op.message().payloadSchema());
    }

    // ── A literal payload against the message's schema ───────────────────────────────────────────

    private static Object valueAt(Map<?, ?> payload, List<String> path) {
        Object current = payload;
        for (var name : path) current = current instanceof Map<?, ?> m ? m.get(name) : null;
        return current;
    }

    /**
     * Required and unknown members of every object the payload spells out, and the type of every literal: a
     * template ({@code ${…}}) may render anything, so it is not checked.
     */
    @SuppressWarnings("unchecked")
    static void payloadProblems(Map<String, Object> root, Map<String, Object> schemaNode, Object value, String at, List<String> problems) {
        var schema = AsyncApiOperations.schemaAt(root, schemaNode);
        if (schema == null || value == null) return;
        if (value instanceof String text && text.contains("${")) return;
        var type = schema.get("type") instanceof String t ? t : schema.get("properties") != null ? "object" : null;
        if (value instanceof Map<?, ?> map) {
            if (type != null && !"object".equals(type)) {
                problems.add(at + " is an object, the schema says " + type);
                return;
            }
            var properties = schema.get("properties") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.<String, Object>of();
            if (schema.get("required") instanceof List<?> required) {
                for (var name : required) if (!map.containsKey(name)) problems.add(at + "." + name + " is required");
            }
            if (Boolean.FALSE.equals(schema.get("additionalProperties"))) {
                for (var name : map.keySet()) if (!properties.containsKey(String.valueOf(name))) problems.add(at + "." + name + " is not in the schema");
            }
            for (var entry : map.entrySet()) {
                if (properties.get(String.valueOf(entry.getKey())) instanceof Map<?, ?> property) {
                    payloadProblems(root, (Map<String, Object>) property, entry.getValue(), at + "." + entry.getKey(), problems);
                }
            }
            return;
        }
        if (value instanceof List<?> list) {
            if (type != null && !"array".equals(type)) problems.add(at + " is a list, the schema says " + type);
            else if (schema.get("items") instanceof Map<?, ?> items) {
                for (int i = 0; i < list.size(); i++) payloadProblems(root, (Map<String, Object>) items, list.get(i), at + "[" + i + "]", problems);
            }
            return;
        }
        if (type == null) return;
        boolean fits = switch (type) {
            case "string" -> value instanceof String;
            case "integer" -> value instanceof Integer || value instanceof Long || value instanceof java.math.BigInteger;
            case "number" -> value instanceof Number;
            case "boolean" -> value instanceof Boolean;
            case "null" -> false;
            default -> false;
        };
        if (!fits) problems.add(at + " is " + value.getClass().getSimpleName().toLowerCase() + " " + value + ", the schema says " + type);
    }
}
