package io.mateu.workflow.integration.specs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.InputFormat;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialect;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.keyword.AnnotationKeyword;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Checks values against the schemas of an operation's contract ({@link OpenApiOperations}): OpenAPI 3.0 schemas as
 * draft-07 with OpenAPI's own keywords as annotations and {@code nullable} turned into a {@code null} type; 3.1 as
 * 2020-12. A schema's local {@code $ref}s resolve into the contract's {@code components}.
 */
public final class OpenApiRequestValidator {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> OAS_KEYWORDS = List.of("nullable", "example", "discriminator", "xml",
            "externalDocs", "deprecated", "components", "$defs");
    private static final SchemaRegistry OAS30 = SchemaRegistry.withDialect(dialect(Dialects.getDraft7()));
    private static final SchemaRegistry OAS31 = SchemaRegistry.withDialect(dialect(Dialects.getDraft202012()));

    private OpenApiRequestValidator() {
    }

    private static Dialect dialect(Dialect base) {
        var builder = Dialect.builder(base);
        OAS_KEYWORDS.forEach(k -> builder.keyword(new AnnotationKeyword(k)));
        return builder.build();
    }

    /** What is wrong with {@code value} under {@code schema}, each message prefixed with {@code where}; empty when it fits. */
    public static List<String> problems(Map<String, Object> contract, Object schema, JsonNode value, String where) {
        if (schema == null) {
            return List.of();
        }
        var oas31 = String.valueOf(contract.get("version")).startsWith("3.1");
        var root = JSON.createObjectNode();
        var wrapped = JSON.createArrayNode();
        JsonNode schemaNode = JSON.valueToTree(schema);
        wrapped.add(oas31 ? schemaNode : nullable(schemaNode.deepCopy()));
        root.set("allOf", wrapped);
        if (contract.get("components") != null) {
            JsonNode components = JSON.valueToTree(contract.get("components"));
            root.set("components", oas31 ? components : nullable(components.deepCopy()));
        }
        var registry = oas31 ? OAS31 : OAS30;
        var errors = registry.getSchema(root.toString(), InputFormat.JSON).validate(String.valueOf(value), InputFormat.JSON);
        var problems = new ArrayList<String>();
        for (var error : errors) {
            var at = String.valueOf(error.getInstanceLocation()).replaceFirst("^\\$", "");
            problems.add(where + at + ": " + error.getMessage().replaceFirst("^\\$[^:]*: ", ""));
        }
        return problems;
    }

    /** OpenAPI 3.0's {@code nullable: true} as a JSON Schema {@code null} type, everywhere in {@code node}. */
    static JsonNode nullable(JsonNode node) {
        if (node instanceof ObjectNode object) {
            if (object.path("nullable").asBoolean(false) && object.path("type").isTextual()) {
                var types = JSON.createArrayNode().add(object.get("type").asText()).add("null");
                object.set("type", types);
            }
            object.properties().forEach(e -> nullable(e.getValue()));
        } else if (node != null && node.isArray()) {
            node.forEach(OpenApiRequestValidator::nullable);
        }
        return node;
    }

    /**
     * A parameter's text as the JSON value its schema describes: a number, a boolean, an array of them (comma
     * separated, OpenAPI's default {@code form}/{@code simple} style), or the text itself.
     */
    public static JsonNode parameterValue(Object schema, List<String> raw) {
        String type = schema instanceof Map<?, ?> m && m.get("type") instanceof String t ? t : null;
        if ("array".equals(type)) {
            Object items = schema instanceof Map<?, ?> m ? m.get("items") : null;
            var array = JSON.createArrayNode();
            for (var text : raw) {
                for (var part : text.split(",", -1)) array.add(scalar(items, part));
            }
            return array;
        }
        return scalar(schema, raw.isEmpty() ? "" : raw.get(0));
    }

    private static JsonNode scalar(Object schema, String text) {
        String type = schema instanceof Map<?, ?> m && m.get("type") instanceof String t ? t : null;
        try {
            if ("integer".equals(type) && text.matches("-?\\d+")) return JSON.getNodeFactory().numberNode(new java.math.BigInteger(text));
            if ("number".equals(type) && text.matches("-?\\d+(\\.\\d+)?([eE][-+]?\\d+)?")) return JSON.getNodeFactory().numberNode(new java.math.BigDecimal(text));
            if ("boolean".equals(type) && (text.equals("true") || text.equals("false"))) return JSON.getNodeFactory().booleanNode(Boolean.parseBoolean(text));
        } catch (NumberFormatException ignored) {
            // left as text: the schema check says what is wrong with it
        }
        return JSON.getNodeFactory().textNode(text);
    }
}
