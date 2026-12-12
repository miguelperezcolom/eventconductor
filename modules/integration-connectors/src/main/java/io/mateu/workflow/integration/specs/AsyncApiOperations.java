package io.mateu.workflow.integration.specs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * One operation of an AsyncAPI 2.6 or 3.0 document reduced to what EventConductor's events need: the destination
 * (the channel), the CloudEvents type (the message), where the message carries its correlation id, its payload
 * schema, and — AsyncAPI 3 — the reply.
 *
 * <ul>
 *   <li><b>destination</b>: the channel's {@code x-eventconductor-destination}, else its id (3.0) or name (2.x)
 *       when that is a valid destination name (letters, digits, '.', '_', '-'); it is the logical name
 *       {@code workflow.events.destinations.<name>} maps to a topic, never the topic itself.</li>
 *   <li><b>type</b>: the message's {@code x-eventconductor-type}, else its {@code name}, else its
 *       {@code messageId} (2.x) or its key (3.0).</li>
 *   <li><b>correlation</b>: the message's {@code correlationId.location}: {@code $message.payload#/a/b} or
 *       {@code $message.header#/x}.</li>
 * </ul>
 * In 2.x the operation is looked up by {@code operationId} under {@code publish} or {@code subscribe}; the direction
 * is not enforced (documents describe either side of the conversation).
 */
public final class AsyncApiOperations {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern DESTINATION = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern LOCATION = Pattern.compile("\\$message\\.(payload|header)#/?(.*)");

    private AsyncApiOperations() {
    }

    /** Where a message carries its correlation id: in the payload or in a header, at a path of names. */
    public record Correlation(boolean header, List<String> path) {
        /** The value as a template over an inbound event's context. */
        public String eventTemplate() {
            return "${" + (header ? "extensions." : "data.") + String.join(".", path) + "}";
        }
    }

    public record Message(String type, Map<String, Object> payloadSchema, Correlation correlation) {
    }

    public record Operation(String id, String action, String destination, Message message, Operation reply) {
    }

    /** The operation, or an exception naming {@code where}. */
    public static Operation operation(JsonNode doc, String operationId, String where) {
        var version = doc == null ? "" : doc.path("asyncapi").asText("");
        if (version.startsWith("3.")) return v3(doc, operationId, where);
        if (version.startsWith("2.")) return v2(doc, operationId, where);
        throw new IllegalStateException(where + ": the document is not an AsyncAPI 2.x or 3.x document.");
    }

    private static Operation v3(JsonNode doc, String operationId, String where) {
        var op = doc.path("operations").path(operationId);
        if (!op.isObject()) {
            throw new IllegalStateException(where + ": the document has no operation '" + operationId + "' (operations: "
                    + names(doc.path("operations")) + ").");
        }
        var channelRef = op.path("channel").path("$ref").asText("");
        var channelId = channelRef.replaceFirst("^#/channels/", "");
        var channel = resolve(doc, op.path("channel"));
        var message = firstMessage(doc, op.path("messages"), channel, where + ": operation '" + operationId + "'");
        Operation reply = null;
        var replyNode = resolve(doc, op.path("reply"));
        if (replyNode.isObject() && !replyNode.isEmpty()) {
            var replyChannelRef = replyNode.path("channel").path("$ref").asText("");
            var replyChannel = resolve(doc, replyNode.path("channel"));
            var replyMessage = firstMessage(doc, replyNode.path("messages"), replyChannel, where + ": the reply of '" + operationId + "'");
            reply = new Operation(operationId + ".reply", "receive",
                    destination(replyChannel, replyChannelRef.replaceFirst("^#/channels/", ""), where + ": the reply of '" + operationId + "'"),
                    replyMessage, null);
        }
        return new Operation(operationId, op.path("action").asText(""), destination(channel, channelId, where + ": operation '" + operationId + "'"),
                message, reply);
    }

    private static Message firstMessage(JsonNode doc, JsonNode messages, JsonNode channel, String where) {
        JsonNode node = messages.isArray() && !messages.isEmpty() ? messages.get(0) : null;
        String key = null;
        if (node == null) {
            var all = channel.path("messages");
            if (all.isObject() && all.size() > 0) {
                key = all.fieldNames().next();
                node = all.get(key);
            }
        } else {
            var ref = node.path("$ref").asText("");
            key = ref.isEmpty() ? null : ref.substring(ref.lastIndexOf('/') + 1);
        }
        if (node == null) throw new IllegalStateException(where + " has no message.");
        return message(doc, resolve(doc, node), key);
    }

    private static Operation v2(JsonNode doc, String operationId, String where) {
        for (var entry : doc.path("channels").properties()) {
            var channel = resolve(doc, entry.getValue());
            for (var action : List.of("publish", "subscribe")) {
                var op = channel.path(action);
                if (op.isObject() && operationId.equals(op.path("operationId").asText(null))) {
                    var messageNode = resolve(doc, op.path("message"));
                    if (messageNode.has("oneOf") && messageNode.get("oneOf").size() > 0) {
                        messageNode = resolve(doc, messageNode.get("oneOf").get(0));
                    }
                    if (!messageNode.isObject() || messageNode.isEmpty()) {
                        throw new IllegalStateException(where + ": operation '" + operationId + "' has no message.");
                    }
                    var key = op.path("message").path("$ref").asText("");
                    return new Operation(operationId, action, destination(channel, entry.getKey(), where + ": operation '" + operationId + "'"),
                            message(doc, messageNode, key.isEmpty() ? null : key.substring(key.lastIndexOf('/') + 1)), null);
                }
            }
        }
        throw new IllegalStateException(where + ": the document has no operation with operationId '" + operationId + "'.");
    }

    private static String destination(JsonNode channel, String id, String where) {
        var explicit = channel.path("x-eventconductor-destination").asText("");
        if (!explicit.isBlank()) return explicit.trim();
        if (id != null && DESTINATION.matcher(id).matches()) return id;
        throw new IllegalStateException(where + ": channel '" + id + "' is not a destination name; give the channel"
                + " x-eventconductor-destination, or the step or trigger a destination of its own.");
    }

    private static Message message(JsonNode doc, JsonNode message, String key) {
        var type = firstText(message.path("x-eventconductor-type"), message.path("name"), message.path("messageId"));
        if (type == null) type = key;
        Map<String, Object> schema = null;
        var payload = message.path("payload");
        if (payload.isObject()) {
            // 3.0's multi-format schema object: {schemaFormat, schema}
            if (payload.has("schemaFormat") && payload.has("schema")) payload = payload.get("schema");
            var root = new LinkedHashMap<String, Object>();
            root.put("allOf", List.of(JSON.convertValue(payload, Object.class)));
            var components = doc.path("components").path("schemas");
            if (components.isObject() && !components.isEmpty()) {
                root.put("components", Map.of("schemas", JSON.convertValue(components, Object.class)));
            }
            schema = root;
        }
        Correlation correlation = null;
        var location = resolve(doc, message.path("correlationId")).path("location").asText("");
        var matcher = LOCATION.matcher(location);
        if (matcher.matches()) {
            var path = new ArrayList<String>();
            for (var part : matcher.group(2).split("/")) if (!part.isBlank()) path.add(part.replace("~1", "/").replace("~0", "~"));
            if (!path.isEmpty()) correlation = new Correlation("header".equals(matcher.group(1)), path);
        }
        return new Message(type, schema, correlation);
    }

    /** The payload's schema, {@code $ref}s followed, at {@code path} of property names; null when it cannot say. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> schemaAt(Map<String, Object> root, Map<String, Object> node) {
        Map<String, Object> current = node;
        for (int hop = 0; hop < 10 && current != null && current.get("$ref") instanceof String ref && ref.startsWith("#/"); hop++) {
            Object target = root;
            for (var part : ref.substring(2).split("/")) target = target instanceof Map<?, ?> m ? m.get(part) : null;
            current = target instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        }
        if (current != null && current.get("allOf") instanceof List<?> all && all.size() == 1 && all.get(0) instanceof Map<?, ?> only
                && current.get("properties") == null) {
            return schemaAt(root, (Map<String, Object>) only);
        }
        return current;
    }

    private static String firstText(JsonNode... nodes) {
        for (var node : nodes) if (node.isTextual() && !node.asText().isBlank()) return node.asText().trim();
        return null;
    }

    private static JsonNode resolve(JsonNode doc, JsonNode node) {
        for (int hop = 0; hop < 10 && node != null && node.has("$ref"); hop++) {
            var ref = node.path("$ref").asText("");
            if (!ref.startsWith("#/")) return node;
            node = doc.at(ref.substring(1));
        }
        return node == null ? com.fasterxml.jackson.databind.node.MissingNode.getInstance() : node;
    }

    private static List<String> names(JsonNode node) {
        var names = new ArrayList<String>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
