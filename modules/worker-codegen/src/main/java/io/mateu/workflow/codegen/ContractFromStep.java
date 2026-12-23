package io.mateu.workflow.codegen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A task contract drafted from an {@code ACTION} step, for "Generate worker…" on a step that has none yet:
 *
 * <ul>
 *   <li>id — the step's {@code task} (without its version), or else the step id; version — the one in
 *   {@code task: id@n}, or 1; topic — the step's, or the id; description — the step's name;</li>
 *   <li>input — one required attribute per key of the step's {@code input:} mapping. A constant gives its type
 *   (a number, a boolean, a list, a map); a template is text unless it is obviously a number, a boolean or a
 *   date. Anything unsure is {@code string}: the contract is a draft to review;</li>
 *   <li>output — what the step's {@code output:} expressions read from the worker's reply: {@code id} reads
 *   {@code id}, {@code result.total} reads {@code total}; an expression that names nothing plainly gives its
 *   key. Without {@code output:}, the names in {@code outputVariables}.</li>
 * </ul>
 *
 * {@link #withTaskReference} then sets {@code task:} on the step, touching nothing else in the file.
 */
public final class ContractFromStep {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern RESULT_FIELD = Pattern.compile("result\\s*(?:\\.\\s*([A-Za-z_][A-Za-z0-9_]*)|\\[\\s*['\"]([^'\"]+)['\"]\\s*])");
    private static final Pattern WHOLE_TEMPLATE = Pattern.compile("\\$\\{([^{}]*)}");
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern DATETIME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?(Z|[+-]\\d{2}:?\\d{2})?");
    private static final Pattern NUMERIC_EXPRESSION = Pattern.compile(".*(\\.size\\(\\)|\\blength\\b|[*/%-]\\s*\\d|\\d\\s*[*/%+-]).*");
    private static final Pattern BOOLEAN_EXPRESSION = Pattern.compile(".*(==|!=|<=|>=|[<>]|\\b(and|or|not|empty)\\b|&&|\\|\\|).*");

    private ContractFromStep() {
    }

    /** Whether "Generate worker…" applies: an ACTION step. */
    public static boolean applies(JsonNode step) {
        return step != null && "ACTION".equals(step.path("type").asText());
    }

    /** The contract drafted from {@code step}; {@code group} may be null (then the id). */
    public static ObjectNode contract(JsonNode step, String group) {
        var reference = taskReference(step);
        var id = reference[0];
        var version = Integer.parseInt(reference[1]);
        var contract = NODES.objectNode();
        contract.put("id", id);
        contract.put("version", version);
        contract.put("group", group == null || group.isBlank() ? id : group);
        contract.put("topic", step.hasNonNull("topic") && !step.get("topic").asText().contains("${")
                ? step.get("topic").asText() : id);
        if (step.hasNonNull("name")) {
            contract.put("description", step.get("name").asText());
        }
        var input = step.get("input");
        if (input != null && input.isObject() && !input.isEmpty()) {
            var attributes = contract.putObject("input");
            input.fields().forEachRemaining(e -> {
                var attribute = attributes.putObject(e.getKey());
                typeOf(e.getValue(), attribute);
                attribute.put("required", true);
            });
        }
        var outputs = outputNames(step);
        if (!outputs.isEmpty()) {
            var attributes = contract.putObject("output");
            outputs.forEach(name -> attributes.putObject(name).put("type", "string"));
        }
        return contract;
    }

    /** {@code [id, version]}: from the step's {@code task:}, or the step id at version 1. */
    public static String[] taskReference(JsonNode step) {
        var task = step.hasNonNull("task") ? step.get("task").asText().trim() : "";
        if (task.isEmpty() || task.contains("${")) {
            return new String[] {step.path("id").asText("task"), "1"};
        }
        var at = task.lastIndexOf('@');
        if (at > 0 && task.substring(at + 1).matches("\\d+")) {
            return new String[] {task.substring(0, at), task.substring(at + 1)};
        }
        return new String[] {task, "1"};
    }

    private static void typeOf(JsonNode value, ObjectNode attribute) {
        if (value.isIntegralNumber()) {
            attribute.put("type", "integer");
        } else if (value.isNumber()) {
            attribute.put("type", "number");
        } else if (value.isBoolean()) {
            attribute.put("type", "boolean");
        } else if (value.isObject()) {
            attribute.put("type", "object");
        } else if (value.isArray()) {
            attribute.put("type", "array");
            var items = attribute.putObject("items");
            var first = value.isEmpty() ? null : value.get(0);
            if (first != null && !(first.isTextual() && first.asText().contains("${"))) {
                typeOf(first, items);
            } else {
                items.put("type", "string");
            }
        } else {
            attribute.put("type", textType(value.asText()));
        }
    }

    private static String textType(String text) {
        var trimmed = text.trim();
        Matcher whole = WHOLE_TEMPLATE.matcher(trimmed);
        if (whole.matches()) {
            var expression = whole.group(1).trim();
            if (BOOLEAN_EXPRESSION.matcher(expression).matches() && !expression.contains("??")) {
                return "boolean";
            }
            if (NUMERIC_EXPRESSION.matcher(expression).matches()) {
                return "number";
            }
            return "string";
        }
        if (DATETIME.matcher(trimmed).matches() && trimmed.contains("T")) {
            return "datetime";
        }
        if (DATE.matcher(trimmed).matches()) {
            return "date";
        }
        return "string";
    }

    private static List<String> outputNames(JsonNode step) {
        var names = new LinkedHashSet<String>();
        var output = step.get("output");
        if (output != null && output.isObject()) {
            output.fields().forEachRemaining(e -> {
                var expression = e.getValue().isTextual() ? e.getValue().asText().trim() : "";
                if (IDENTIFIER.matcher(expression).matches() && !expression.equals("result")) {
                    names.add(expression);
                    return;
                }
                var fields = RESULT_FIELD.matcher(expression);
                var found = false;
                while (fields.find()) {
                    names.add(fields.group(1) != null ? fields.group(1) : fields.group(2));
                    found = true;
                }
                if (!found) {
                    names.add(e.getKey());
                }
            });
        } else if (step.has("outputVariables") && step.get("outputVariables").isArray()) {
            step.get("outputVariables").forEach(v -> names.add(v.asText()));
        }
        return new ArrayList<>(names);
    }

    /**
     * The workflow text with {@code task: <ref>} on the step {@code stepId}, inserted right under the step's
     * {@code id} line at its indentation; every other byte unchanged. The same text when the step already has
     * a {@code task:}; null when the step is not found or the file is not block YAML (a JSON definition: edit
     * it by hand).
     */
    public static String withTaskReference(String workflow, String stepId, String ref) {
        if (workflow.stripLeading().startsWith("{")) {
            return null;
        }
        var newline = workflow.contains("\r\n") ? "\r\n" : "\n";
        var lines = workflow.split("\r?\n", -1);
        var idLine = Pattern.compile("^(\\s*(?:-\\s+)?)id:\\s*(\"" + Pattern.quote(stepId) + "\"|'" + Pattern.quote(stepId) + "'|"
                + Pattern.quote(stepId) + ")\\s*(#.*)?$");
        for (var i = 0; i < lines.length; i++) {
            var m = idLine.matcher(lines[i]);
            if (!m.matches()) {
                continue;
            }
            var column = m.group(1).length();
            var itemStart = i;
            if (!m.group(1).trim().startsWith("-")) {
                while (itemStart > 0 && !isItemStart(lines[itemStart], column)) {
                    var previous = lines[itemStart - 1];
                    if (!previous.isBlank() && indent(previous) < column - 2) {
                        break;
                    }
                    itemStart--;
                }
                if (!isItemStart(lines[itemStart], column)) {
                    continue;
                }
            }
            var end = itemStart + 1;
            while (end < lines.length && (lines[end].isBlank() || lines[end].stripLeading().startsWith("#")
                    || indent(lines[end]) >= column)) {
                end++;
            }
            for (var j = itemStart; j < end; j++) {
                var keyed = j == itemStart ? lines[j].substring(Math.min(column, lines[j].length())) : lines[j];
                if ((j == itemStart || indent(lines[j]) == column) && keyed.strip().startsWith("task:")) {
                    return workflow;
                }
            }
            var out = new StringBuilder();
            for (var j = 0; j < lines.length; j++) {
                out.append(lines[j]);
                if (j < lines.length - 1) {
                    out.append(newline);
                }
                if (j == i) {
                    out.append(" ".repeat(column)).append("task: ").append(ref);
                    out.append(j < lines.length - 1 ? newline : "");
                }
            }
            return out.toString();
        }
        return null;
    }

    private static boolean isItemStart(String line, int column) {
        var stripped = line.stripLeading();
        return stripped.startsWith("- ") && indent(line) + 2 == column;
    }

    private static int indent(String line) {
        var n = 0;
        while (n < line.length() && line.charAt(n) == ' ') {
            n++;
        }
        return n;
    }
}
