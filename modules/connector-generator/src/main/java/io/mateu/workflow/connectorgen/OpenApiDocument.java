package io.mateu.workflow.connectorgen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

/**
 * An OpenAPI 3.x document, with its local references resolved on demand. Only references into the document
 * itself ({@code #/components/schemas/Pet}) are followed: a reference to another file or URL is never fetched —
 * reading one document is all the generator does — and reads as an unknown schema, with a note.
 */
final class OpenApiDocument {

    /** How deep a reference chain or a nested allOf may go before it is taken for a cycle. */
    private static final int MAX_DEPTH = 32;

    private final JsonNode root;
    private final Consumer<String> notes;
    private final Set<String> externalReported = new LinkedHashSet<>();

    OpenApiDocument(JsonNode root, Consumer<String> notes) {
        this.root = root;
        this.notes = notes;
    }

    JsonNode root() {
        return root;
    }

    /** {@code node}, or what its {@code $ref} points to (followed through chains); missing when it cannot be resolved. */
    JsonNode resolve(JsonNode node) {
        var current = node;
        for (int depth = 0; current != null && current.isObject() && current.has("$ref"); depth++) {
            if (depth > MAX_DEPTH) {
                return MissingNode.getInstance();
            }
            var ref = current.path("$ref").asText();
            if (!ref.startsWith("#/")) {
                if (externalReported.add(ref)) {
                    notes.accept("The reference '" + ref + "' points outside the document and is not followed:"
                            + " what it describes is left untyped.");
                }
                return MissingNode.getInstance();
            }
            current = root.at(ref.substring(1).replace("%7B", "{").replace("%7D", "}"));
            if (current.isMissingNode()) {
                notes.accept("The reference '" + ref + "' does not resolve in the document.");
                return current;
            }
        }
        return current == null ? MissingNode.getInstance() : current;
    }

    /**
     * A schema resolved, with {@code allOf} folded in: the properties and required names of every part. A
     * {@code oneOf} / {@code anyOf} is left as it is — which branch applies is the caller's to say.
     */
    JsonNode schema(JsonNode node) {
        return schema(node, 0);
    }

    private JsonNode schema(JsonNode node, int depth) {
        var schema = resolve(node);
        if (depth > MAX_DEPTH || !schema.isObject() || !schema.has("allOf")) {
            return schema;
        }
        var merged = JsonNodeFactory.instance.objectNode();
        var properties = JsonNodeFactory.instance.objectNode();
        var required = JsonNodeFactory.instance.arrayNode();
        var requiredNames = new LinkedHashSet<String>();
        Consumer<JsonNode> fold = part -> {
            part.properties().forEach(entry -> {
                switch (entry.getKey()) {
                    case "allOf" -> { }
                    case "properties" -> entry.getValue().properties()
                            .forEach(property -> properties.set(property.getKey(), property.getValue()));
                    case "required" -> entry.getValue().forEach(name -> requiredNames.add(name.asText()));
                    default -> {
                        if (!merged.has(entry.getKey())) {
                            merged.set(entry.getKey(), entry.getValue());
                        }
                    }
                }
            });
        };
        for (var part : schema.path("allOf")) {
            var resolved = schema(part, depth + 1);
            if (resolved.isObject()) {
                fold.accept(resolved);
            }
        }
        fold.accept(schema);
        if (!properties.isEmpty()) {
            merged.set("properties", properties);
            if (!merged.has("type")) {
                merged.put("type", "object");
            }
        }
        requiredNames.forEach(required::add);
        if (!required.isEmpty()) {
            merged.set("required", required);
        }
        return merged;
    }

    /**
     * The connector type of a schema — {@code string}, {@code number}, {@code integer}, {@code boolean},
     * {@code object} or {@code array} — or null when the schema does not say (or says several things).
     */
    String type(JsonNode schemaNode) {
        var schema = schema(schemaNode);
        if (!schema.isObject()) {
            return null;
        }
        var type = schema.path("type");
        String name = null;
        if (type.isTextual()) {
            name = type.asText();
        } else if (type.isArray()) {
            // OpenAPI 3.1: [string, "null"] is a nullable string.
            var named = new LinkedHashSet<String>();
            type.forEach(t -> {
                if (!"null".equals(t.asText())) {
                    named.add(t.asText());
                }
            });
            name = named.size() == 1 ? named.iterator().next() : null;
        } else if (schema.has("properties")) {
            name = "object";
        } else if (schema.has("items")) {
            name = "array";
        }
        return name != null && io.mateu.workflow.analysis.ConnectorRules.INPUT_TYPES.contains(name) ? name : null;
    }
}
