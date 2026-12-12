package io.mateu.workflow.analysis;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The AsyncAPI 3.0 document of a workflow definition (as the map its file parses to): what the workflow says on
 * which destination, and what it listens for.
 * <ul>
 *   <li>each {@code PUBLISH_EVENT} is a {@code send} operation on its destination's channel, its message named by
 *       the event type, its payload schema read from the payload it spells out (or the AsyncAPI message it names);
 *       an {@code awaitReply} with an {@code onEvent} is the operation's {@code reply};</li>
 *   <li>each event trigger and each {@code onEvent} wait (WAIT_FOR_MESSAGE, awaitReply) is a {@code receive};</li>
 *   <li>each {@code ACTION} step is a {@code send} on its task topic, the payload the task contract's input
 *       schema when {@code taskInput} knows it (by the step's {@code task} reference, else its topic).</li>
 * </ul>
 * Channels are keyed by the logical destination; {@code x-eventconductor-destination} repeats it so the document
 * reads back into the same destinations, and the address is the destination (map it to a topic as
 * {@code workflow.events.destinations.<name>.topic} does). Steps of inline PROCESS bodies are included.
 */
public final class AsyncApiExporter {

    private static final Pattern KEY = Pattern.compile("[^A-Za-z0-9._-]");

    private AsyncApiExporter() {
    }

    /** The document; {@code taskInput} gives a task's input as a JSON schema, or null when it does not know it. */
    public static Map<String, Object> export(Map<String, Object> definition, Function<String, Map<String, Object>> taskInput) {
        var doc = new LinkedHashMap<String, Object>();
        doc.put("asyncapi", "3.0.0");
        var info = new LinkedHashMap<String, Object>();
        var id = text(definition.get("id"));
        info.put("title", text(definition.get("name")) != null ? text(definition.get("name")) : id);
        info.put("version", definition.get("version") == null ? "1" : String.valueOf(definition.get("version")));
        info.put("description", "Events of EventConductor workflow '" + id + "': what it publishes, what starts it and"
                + " what it waits for, and the tasks it dispatches.");
        info.put("x-eventconductor-workflow", id);
        doc.put("info", info);
        var builder = new Builder(taskInput == null ? t -> null : taskInput);
        if (definition.get("triggers") instanceof List<?> triggers) {
            for (var t : triggers) {
                if (!(t instanceof Map<?, ?> trigger) || trigger.get("poll") != null || trigger.get("openapi") != null) continue;
                var destination = text(trigger.get("destination"));
                var type = text(trigger.get("type"));
                if ((destination == null || type == null) && builder.external("trigger-" + text(trigger.get("id")), trigger)) continue;
                if (destination == null || type == null) continue;
                var schema = trigger.get("messageSchema") instanceof Map<?, ?> m ? cast(m) : null;
                builder.operation("trigger-" + (text(trigger.get("id")) != null ? text(trigger.get("id")) : type), "receive",
                        destination, type, schema, "Starts a process of the workflow (trigger).", null);
            }
        }
        builder.steps(definition.get("steps"), "");
        doc.put("channels", builder.channels);
        doc.put("operations", builder.operations);
        if (!builder.messages.isEmpty()) doc.put("components", Map.of("messages", builder.messages));
        return doc;
    }

    private static final class Builder {
        final Function<String, Map<String, Object>> taskInput;
        final Map<String, Object> channels = new LinkedHashMap<>();
        final Map<String, Object> operations = new LinkedHashMap<>();
        final Map<String, Object> messages = new LinkedHashMap<>();

        Builder(Function<String, Map<String, Object>> taskInput) {
            this.taskInput = taskInput;
        }

        void steps(Object steps, String prefix) {
            if (!(steps instanceof List<?> list)) return;
            for (var s : list) {
                if (!(s instanceof Map<?, ?> step)) continue;
                var id = prefix + text(step.get("id"));
                var type = text(step.get("type"));
                if ("PUBLISH_EVENT".equals(type) && step.get("event") instanceof Map<?, ?> event
                        && (text(event.get("destination")) == null || text(event.get("type")) == null)) {
                    external(id, event);
                } else if ("PUBLISH_EVENT".equals(type) && step.get("event") instanceof Map<?, ?> event) {
                    Map<String, Object> reply = null;
                    if (step.get("awaitReply") instanceof Map<?, ?> await && await.get("onEvent") instanceof Map<?, ?> on
                            && text(on.get("destination")) != null && text(on.get("type")) != null) {
                        var replyChannel = channel(text(on.get("destination")));
                        var replyMessage = message(replyChannel, text(on.get("type")), null);
                        reply = new LinkedHashMap<>();
                        reply.put("channel", ref("#/channels/" + replyChannel));
                        reply.put("messages", List.of(ref("#/channels/" + replyChannel + "/messages/" + replyMessage)));
                    }
                    var payload = event.get("payload");
                    operation(id, "send", text(event.get("destination")), text(event.get("type")),
                            payload == null ? null : schemaOf(payload), "Published by step '" + id + "'.", reply);
                }
                if (step.get("onEvent") instanceof Map<?, ?> on && (text(on.get("destination")) == null || text(on.get("type")) == null)) {
                    external(id, on);
                } else if (step.get("onEvent") instanceof Map<?, ?> on) {
                    operation(id, "receive", text(on.get("destination")), text(on.get("type")), null,
                            "Awaited by step '" + id + "'.", null);
                }
                if ("ACTION".equals(type)) {
                    var topic = text(step.get("topic"));
                    var task = text(step.get("task"));
                    var schema = task != null ? taskInput.apply(task) : null;
                    if (schema == null && topic != null) schema = taskInput.apply(topic);
                    var address = topic != null ? topic : task != null ? task.replaceFirst("@.*$", "") : null;
                    if (address != null) {
                        operation(id, "send", "task." + address, task != null ? task : address, schema,
                                "Task dispatched by step '" + id + "' (worker topic " + address + ").", null);
                    }
                }
                steps(step.get("steps"), id + ".");
            }
        }

        /**
         * A definition as written may leave destination and type to the AsyncAPI document it names: the operation
         * is then that document's, by reference (resolve it with the document next to this one, or export the
         * deployed definition, where they are filled in).
         */
        boolean external(String id, Map<?, ?> node) {
            var document = text(node.get("asyncapi"));
            var operation = text(node.get("operation"));
            if (document == null || operation == null) return false;
            var key = KEY.matcher(id).replaceAll("_");
            while (operations.containsKey(key)) key = key + "_";
            operations.put(key, ref(document + "#/operations/" + operation.replace("~", "~0").replace("/", "~1")));
            return true;
        }

        void operation(String id, String action, String destination, String type, Map<String, Object> payload,
                       String description, Map<String, Object> reply) {
            if (destination == null || type == null) return;
            var channel = channel(destination);
            var message = message(channel, type, payload);
            var operation = new LinkedHashMap<String, Object>();
            operation.put("action", action);
            operation.put("channel", ref("#/channels/" + channel));
            operation.put("messages", List.of(ref("#/channels/" + channel + "/messages/" + message)));
            operation.put("description", description);
            if (reply != null) operation.put("reply", reply);
            var key = KEY.matcher(id).replaceAll("_");
            while (operations.containsKey(key)) key = key + "_";
            operations.put(key, operation);
        }

        @SuppressWarnings("unchecked")
        String channel(String destination) {
            var key = KEY.matcher(destination).replaceAll("_");
            channels.computeIfAbsent(key, k -> {
                var channel = new LinkedHashMap<String, Object>();
                channel.put("address", destination);
                channel.put("x-eventconductor-destination", destination);
                channel.put("messages", new LinkedHashMap<String, Object>());
                return channel;
            });
            return key;
        }

        @SuppressWarnings("unchecked")
        String message(String channel, String type, Map<String, Object> payload) {
            var key = KEY.matcher(type).replaceAll("_");
            var channelMessages = (Map<String, Object>) ((Map<String, Object>) channels.get(channel)).get("messages");
            channelMessages.putIfAbsent(key, ref("#/components/messages/" + key));
            var existing = (Map<String, Object>) messages.get(key);
            if (existing == null) {
                var message = new LinkedHashMap<String, Object>();
                message.put("name", type);
                message.put("x-eventconductor-type", type);
                message.put("payload", payload == null ? Map.of("type", "object") : payload);
                messages.put(key, message);
            } else if (payload != null && Map.of("type", "object").equals(existing.get("payload"))) {
                existing.put("payload", payload);
            }
            return key;
        }
    }

    /** A payload template's shape: members by name, a literal's JSON type; a template may be anything. */
    static Map<String, Object> schemaOf(Object value) {
        var schema = new LinkedHashMap<String, Object>();
        if (value instanceof Map<?, ?> map) {
            schema.put("type", "object");
            var properties = new LinkedHashMap<String, Object>();
            map.forEach((k, v) -> properties.put(String.valueOf(k), schemaOf(v)));
            schema.put("properties", properties);
            schema.put("required", new ArrayList<>(properties.keySet()));
        } else if (value instanceof List<?> list) {
            schema.put("type", "array");
            if (!list.isEmpty()) schema.put("items", schemaOf(list.get(0)));
        } else if (value instanceof String text && !text.contains("${")) {
            schema.put("type", "string");
        } else if (value instanceof Integer || value instanceof Long) {
            schema.put("type", "integer");
        } else if (value instanceof Number) {
            schema.put("type", "number");
        } else if (value instanceof Boolean) {
            schema.put("type", "boolean");
        }
        return schema;
    }

    /** A task contract's {@code input} (name → {type, required, description, items}) as a JSON schema. */
    public static Map<String, Object> taskInputSchema(Map<String, ?> input) {
        var schema = new LinkedHashMap<String, Object>();
        schema.put("type", "object");
        var properties = new LinkedHashMap<String, Object>();
        var required = new ArrayList<String>();
        if (input != null) {
            input.forEach((name, a) -> {
                properties.put(name, attribute(a));
                if (a instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("required"))) required.add(name);
            });
        }
        schema.put("properties", properties);
        if (!required.isEmpty()) schema.put("required", required);
        return schema;
    }

    private static Map<String, Object> attribute(Object a) {
        var property = new LinkedHashMap<String, Object>();
        if (a instanceof Map<?, ?> m) {
            var type = text(m.get("type"));
            if (type != null) {
                var t = type.toLowerCase();
                property.put("type", switch (t) {
                    case "int", "long" -> "integer";
                    case "decimal", "double", "float" -> "number";
                    case "bool" -> "boolean";
                    case "date", "datetime", "date-time", "text" -> "string";
                    case "map", "json" -> "object";
                    case "list" -> "array";
                    default -> t;
                });
                if (t.startsWith("date")) property.put("format", t.equals("date") ? "date" : "date-time");
            }
            if (text(m.get("description")) != null) property.put("description", text(m.get("description")));
            if (m.get("items") != null) property.put("items", attribute(m.get("items")));
        }
        return property;
    }

    private static Map<String, Object> ref(String ref) {
        return Map.of("$ref", ref);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private static String text(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }
}
