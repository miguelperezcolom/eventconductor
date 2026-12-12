package io.mateu.workflow.codegen;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The Java names and sample values one worker project uses, derived from its spec. */
final class JavaNames {

    final String pkg;
    final String genPkg;
    /** Where the input/output records and the task interface live: {@link #genPkg}, or the Maven goal's for Spring. */
    final String typesPkg;
    final String pascal;
    final String input;
    final String output;
    final String task;
    final String binding;
    final String handler;
    final String ref;
    final String artifactId;
    final boolean hasInput;
    final boolean hasOutput;
    private final JsonNode contract;

    JavaNames(WorkerSpec spec) {
        contract = spec.contract();
        pkg = spec.basePackageOrDefault();
        var spring = spec.target() == WorkerTarget.SPRING_MODULE || spec.target() == WorkerTarget.SPRING_SERVICE;
        genPkg = pkg + ".generated";
        typesPkg = spring ? pkg + "." + Names.groupPackage(spec.group()) : genPkg;
        pascal = Names.pascal(spec.id());
        var base = pascal + "V" + spec.version();
        input = base + "Input";
        output = base + "Output";
        task = base + "Task";
        binding = base + "Binding";
        handler = pascal + "Handler";
        ref = spec.id() + "@" + spec.version();
        artifactId = spec.artifactIdOrDefault();
        hasInput = TaskSourceGenerator.hasAttributes(contract.get("input"));
        hasOutput = TaskSourceGenerator.hasAttributes(contract.get("output"));
    }

    String inputType() {
        return hasInput ? input : "Void";
    }

    String outputType() {
        return hasOutput ? output : "Void";
    }

    /** The imports of the types a handler names, from {@link #typesPkg}. */
    String typeImports() {
        return "import " + typesPkg + "." + task + ";\n"
                + (hasInput ? "import " + typesPkg + "." + input + ";\n" : "")
                + (hasOutput ? "import " + typesPkg + "." + output + ";\n" : "");
    }

    /** The starter handler's body: a placeholder output, typed, to replace with the business logic. */
    String starterBody(String indent) {
        if (!hasOutput) {
            return indent + "// TODO: the task's business logic.\n" + indent + "return null;";
        }
        var values = new ArrayList<String>();
        contract.get("output").fields().forEachRemaining(e -> values.add(javaSample(e.getValue(), e.getKey())));
        return indent + "// TODO: the task's business logic. A placeholder answer until then:\n"
                + indent + "return new " + output + "(" + String.join(", ", values) + ");";
    }

    /** {@code Map.entry("name", "text"), …}: the input as the engine sends it (strings), for {@code Map.ofEntries}. */
    String sampleVariables() {
        if (!hasInput) {
            return "";
        }
        var entries = new ArrayList<String>();
        sampleWire(contract.get("input")).forEach(e ->
                entries.add("Map.entry(\"" + TaskSourceGenerator.escape(e.getKey()) + "\", \""
                        + TaskSourceGenerator.escape(e.getValue()) + "\")"));
        return String.join(", ", entries);
    }

    /** {@code Map.entry("name", value), …}: typed start variables for a test process. */
    String sampleStartVariables() {
        if (!hasInput) {
            return "";
        }
        var entries = new ArrayList<String>();
        contract.get("input").fields().forEachRemaining(e -> entries.add("Map.entry(\""
                + TaskSourceGenerator.escape(e.getKey()) + "\", " + startSample(e.getValue(), e.getKey()) + ")"));
        return String.join(", ", entries);
    }

    /** {@code new XInput(…)} with sample values, for a direct call of a handler. */
    String sampleInputRecord() {
        if (!hasInput) {
            return "null";
        }
        var values = new ArrayList<String>();
        contract.get("input").fields().forEachRemaining(e -> values.add(javaSample(e.getValue(), e.getKey())));
        return "new " + typesPkg + "." + input + "(" + String.join(", ", values) + ")";
    }

    /** What a test checks of the output variables: every output is written. */
    String outputAssertion() {
        if (!hasOutput) {
            return ".isEmpty()";
        }
        var keys = new ArrayList<String>();
        contract.get("output").fieldNames().forEachRemaining(k -> keys.add("\"" + TaskSourceGenerator.escape(k) + "\""));
        return ".containsKeys(" + String.join(", ", keys) + ")";
    }

    String recordAssertion() {
        return hasOutput ? ".isNotNull()" : ".isNull()";
    }

    // ------------------------------------------------------------------ sample values, one per type

    /** Sample values as the engine stores them: strings, JSON for structured types. */
    static List<Map.Entry<String, String>> sampleWire(JsonNode attributes) {
        var out = new ArrayList<Map.Entry<String, String>>();
        attributes.fields().forEachRemaining(e -> out.add(Map.entry(e.getKey(), wireSample(e.getValue(), e.getKey()))));
        return out;
    }

    static String wireSample(JsonNode attribute, String name) {
        return switch (attribute.path("type").asText()) {
            case "integer" -> "2";
            case "number" -> "120.5";
            case "boolean" -> "true";
            case "date" -> "2027-05-01";
            case "datetime" -> "2027-05-01T14:00:00";
            case "object" -> "{}";
            case "array" -> "[" + itemWire(attribute.get("items"), name) + "]";
            default -> textSample(name);
        };
    }

    private static String itemWire(JsonNode items, String name) {
        if (items == null) {
            return "\"" + textSample(name) + "\"";
        }
        var type = items.path("type").asText();
        var value = wireSample(items, name);
        return switch (type) {
            case "integer", "number", "boolean", "object", "array" -> value;
            default -> "\"" + value.replace("\"", "\\\"") + "\"";
        };
    }

    /** A sample text for a string attribute: its name, lower case — readable in a test and in a log. */
    static String textSample(String name) {
        return name.replaceAll("[^A-Za-z0-9]+", "-").toLowerCase();
    }

    private String javaSample(JsonNode attribute, String name) {
        return switch (attribute.path("type").asText()) {
            case "integer" -> "2L";
            case "number" -> "new java.math.BigDecimal(\"120.5\")";
            case "boolean" -> "Boolean.TRUE";
            case "date" -> "java.time.LocalDate.parse(\"2027-05-01\")";
            case "datetime" -> "java.time.LocalDateTime.parse(\"2027-05-01T14:00:00\")";
            case "object" -> "com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()";
            case "array" -> "java.util.List.of(" + (attribute.has("items") ? javaSample(attribute.get("items"), name) : "\"" + textSample(name) + "\"") + ")";
            case "string" -> "\"" + TaskSourceGenerator.escape(textSample(name)) + "\"";
            default -> "com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()";
        };
    }

    private String startSample(JsonNode attribute, String name) {
        return switch (attribute.path("type").asText()) {
            case "integer" -> "2";
            case "number" -> "120.5";
            case "boolean" -> "true";
            case "object" -> "Map.of()";
            case "array" -> "java.util.List.of(" + (attribute.has("items") ? startSample(attribute.get("items"), name) : "\"" + textSample(name) + "\"") + ")";
            case "date", "datetime" -> "\"" + wireSample(attribute, name) + "\"";
            default -> "\"" + TaskSourceGenerator.escape(textSample(name)) + "\"";
        };
    }
}
