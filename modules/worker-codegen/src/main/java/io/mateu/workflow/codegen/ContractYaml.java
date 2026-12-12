package io.mateu.workflow.codegen;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Writes a task contract as {@code .ectask.yaml} text in the order the reference documents it (id, version,
 * group, topic, description, input, output, errors). Contracts are small and flat, so this is a few lines
 * rather than a YAML library — which keeps worker-codegen free of one for the IDEs that embed it.
 */
public final class ContractYaml {

    private static final List<String> HEAD = List.of("id", "version", "group", "topic", "description");
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_ .@/-]*");

    private ContractYaml() {
    }

    public static String write(JsonNode contract) {
        var out = new StringBuilder();
        for (var key : HEAD) {
            if (contract.hasNonNull(key)) {
                out.append(key).append(": ").append(scalar(contract.get(key))).append('\n');
            }
        }
        attributes(out, "input", contract.get("input"));
        attributes(out, "output", contract.get("output"));
        var errors = contract.get("errors");
        if (errors != null && errors.isArray() && !errors.isEmpty()) {
            out.append("errors:\n");
            for (var error : errors) {
                out.append("  - code: ").append(scalar(error.get("code"))).append('\n');
                if (error.hasNonNull("description")) {
                    out.append("    description: ").append(scalar(error.get("description"))).append('\n');
                }
            }
        }
        return out.toString();
    }

    private static void attributes(StringBuilder out, String name, JsonNode attributes) {
        if (attributes == null || !attributes.isObject() || attributes.isEmpty()) {
            return;
        }
        out.append(name).append(":\n");
        attributes.fields().forEachRemaining(e -> {
            out.append("  ").append(key(e.getKey())).append(":\n");
            attribute(out, e.getValue(), "    ");
        });
    }

    private static void attribute(StringBuilder out, JsonNode attribute, String indent) {
        out.append(indent).append("type: ").append(scalar(attribute.path("type"))).append('\n');
        if (attribute.path("required").asBoolean(false)) {
            out.append(indent).append("required: true\n");
        }
        if (attribute.hasNonNull("description")) {
            out.append(indent).append("description: ").append(scalar(attribute.get("description"))).append('\n');
        }
        if (attribute.has("items") && attribute.get("items").isObject()) {
            out.append(indent).append("items:\n");
            attribute(out, attribute.get("items"), indent + "  ");
        }
    }

    private static String key(String key) {
        return PLAIN.matcher(key).matches() && !key.contains(" ") ? key : quote(key);
    }

    private static String scalar(JsonNode value) {
        if (value.isNumber() || value.isBoolean()) {
            return value.asText();
        }
        var text = value.asText();
        var reserved = text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false")
                || text.equalsIgnoreCase("null") || text.equalsIgnoreCase("yes") || text.equalsIgnoreCase("no")
                || text.equals("~") || text.matches("[-+]?[0-9.]+([eE][-+]?[0-9]+)?");
        return !reserved && PLAIN.matcher(text).matches() && !text.endsWith(" ") ? text : quote(text);
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
