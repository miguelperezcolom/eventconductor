package io.mateu.workflow.analysis;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules of a connector ({@code .ecconnector}) and of a step that uses one of its operations, on their
 * generic (parsed JSON/YAML) form — shared, as code, by the connectors module (when it loads a connector and
 * expands a step on import) and the Maven plugin (at build). Template expressions are checked by whoever
 * holds a JEXL engine, as for {@link HttpCallRules}.
 */
public final class ConnectorRules {

    public static final Pattern CONNECTOR_ID = Pattern.compile("[a-z0-9][a-z0-9_.-]{0,99}");
    public static final Pattern OPERATION_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}");
    public static final Pattern INPUT_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,99}");
    public static final Set<String> INPUT_TYPES = Set.of("string", "number", "integer", "boolean", "object", "array");
    /**
     * The credential types a connector may say it accepts: the store's ({@code integration-credentials}) and
     * the OAuth2 flows, whose material reaches a request as a bearer token.
     */
    public static final Set<String> AUTH_TYPES = Set.of("basic", "bearer", "api-key", "oauth2-client-credentials",
            "oauth2-authorization-code");
    private static final Set<String> CONNECTOR_FIELDS = Set.of("id", "version", "title", "description", "icon",
            "baseUrl", "auth", "operations", "docs");
    private static final Set<String> OPERATION_FIELDS = Set.of("title", "description", "method", "path", "query",
            "headers", "input", "body", "bodyTemplate", "output", "successStatus", "retryOn", "errorWhen", "errors");
    /** A {@code ${name}} that is exactly one identifier — what a connector template references most. */
    private static final Pattern SIMPLE_REFERENCE = Pattern.compile("\\$\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}");

    /** A parsed {@code <connector>[@<version>]/<operation>} reference; {@code version} null means the latest. */
    public record Reference(String connector, Integer version, String operation) {

        /** The reference pinned to {@code version}, as an expanded step keeps it. */
        public String pinned(int pinnedVersion) {
            return connector + "@" + pinnedVersion + "/" + operation;
        }
    }

    /** The reference in {@code text}, or null when it is not {@code <connector>[@<version>]/<operation>}. */
    public static Reference reference(String text) {
        if (text == null) {
            return null;
        }
        var matcher = HttpCallRules.OPERATION_REFERENCE.matcher(text.trim());
        if (!matcher.matches()) {
            return null;
        }
        return new Reference(matcher.group(1), matcher.group(2) == null ? null : Integer.valueOf(matcher.group(2)),
                matcher.group(3));
    }

    /** Problems with a connector document; empty means it can be loaded. */
    public static List<String> documentProblems(Map<?, ?> connector, String where) {
        var problems = new ArrayList<String>();
        if (connector == null) {
            problems.add(where + " is empty.");
            return problems;
        }
        connector.keySet().stream().map(String::valueOf).filter(key -> !CONNECTOR_FIELDS.contains(key)).sorted()
                .forEach(key -> problems.add(where + " has an unknown field '" + key + "'."));
        var id = connector.get("id");
        if (id == null || !CONNECTOR_ID.matcher(String.valueOf(id)).matches()) {
            problems.add(where + " id must be lower-case letters, digits, '.', '_' or '-' (found '" + id + "').");
        }
        var version = connector.get("version");
        if (!(version instanceof Number number) || number.intValue() < 1 || number.doubleValue() != number.intValue()) {
            problems.add(where + " version must be a whole number from 1 (found '" + version + "').");
        }
        var baseUrl = connector.get("baseUrl");
        if (baseUrl == null || !String.valueOf(baseUrl).matches("(?i)https?://.+")) {
            problems.add(where + " baseUrl must be an http(s) URL (found '" + baseUrl + "').");
        } else if (String.valueOf(baseUrl).contains("${secret:")) {
            problems.add(where + " baseUrl may not reference a secret.");
        }
        var auth = connector.get("auth");
        if (auth != null) {
            if (!(auth instanceof Map<?, ?> authBlock)) {
                problems.add(where + " auth must be { types: [...], scopes: [...] }.");
            } else {
                var types = authBlock.get("types");
                if (!(types instanceof Collection<?> list) || list.isEmpty()
                        || !list.stream().map(String::valueOf).allMatch(AUTH_TYPES::contains)) {
                    problems.add(where + " auth.types must list credential types among " + AUTH_TYPES.stream().sorted().toList()
                            + " (found " + types + ").");
                }
            }
        }
        var operations = connector.get("operations");
        if (!(operations instanceof Map<?, ?> named) || named.isEmpty()) {
            problems.add(where + " must define at least one operation.");
            return problems;
        }
        named.forEach((name, operation) -> operationProblems(String.valueOf(name), operation,
                where + " operation '" + name + "'", problems));
        return problems;
    }

    private static void operationProblems(String name, Object operation, String where, List<String> problems) {
        if (!OPERATION_NAME.matcher(name).matches()) {
            problems.add(where + ": the name must be letters, digits, '.', '_' or '-'.");
        }
        if (!(operation instanceof Map<?, ?> op)) {
            problems.add(where + " must be a map.");
            return;
        }
        op.keySet().stream().map(String::valueOf).filter(key -> !OPERATION_FIELDS.contains(key)).sorted()
                .forEach(key -> problems.add(where + " has an unknown field '" + key + "'."));
        var method = op.get("method") == null ? "GET" : String.valueOf(op.get("method")).toUpperCase();
        if (!HttpCallRules.METHODS.contains(method)) {
            problems.add(where + " method '" + op.get("method") + "' is not one of " + HttpCallRules.METHODS + ".");
        }
        var path = op.get("path");
        if (path != null && !String.valueOf(path).startsWith("/")) {
            problems.add(where + " path must start with '/' (it goes under the connector's baseUrl).");
        }
        if (op.get("body") != null && op.get("bodyTemplate") != null) {
            problems.add(where + " declares both body and bodyTemplate.");
        }
        var declared = new java.util.LinkedHashSet<String>();
        var input = op.get("input");
        if (input != null && !(input instanceof Map<?, ?>)) {
            problems.add(where + " input must map input names to { type, required, description }.");
        } else if (input instanceof Map<?, ?> inputs) {
            inputs.forEach((inputName, spec) -> {
                declared.add(String.valueOf(inputName));
                if (!INPUT_NAME.matcher(String.valueOf(inputName)).matches()) {
                    problems.add(where + " input '" + inputName + "' must be an identifier (letters, digits, '_').");
                }
                if (spec != null && !(spec instanceof Map<?, ?>)) {
                    problems.add(where + " input '" + inputName + "' must be { type, required, description }.");
                } else if (spec instanceof Map<?, ?> inputSpec) {
                    var type = inputSpec.get("type");
                    if (type != null && !INPUT_TYPES.contains(String.valueOf(type))) {
                        problems.add(where + " input '" + inputName + "' type '" + type + "' is not one of "
                                + INPUT_TYPES.stream().sorted().toList() + ".");
                    }
                    if (inputSpec.get("required") != null && !(inputSpec.get("required") instanceof Boolean)) {
                        problems.add(where + " input '" + inputName + "' required must be true or false.");
                    }
                }
            });
        }
        // A ${name} in the request that names no input would always render empty: a typo the author should see.
        for (var field : List.of("path", "query", "headers", "body", "bodyTemplate")) {
            var value = op.get(field);
            if (value == null) {
                continue;
            }
            if (String.valueOf(value).contains("${secret:")) {
                problems.add(where + " " + field + " may not reference a secret: the credential is the step's auth.");
            }
            var matcher = SIMPLE_REFERENCE.matcher(String.valueOf(value));
            while (matcher.find()) {
                if (!declared.contains(matcher.group(1))) {
                    problems.add(where + " " + field + " references '" + matcher.group(1) + "', which is not one of"
                            + " its inputs " + declared + ".");
                }
            }
        }
        var output = op.get("output");
        if (output != null && !(output instanceof Map<?, ?>)) {
            problems.add(where + " output must map output names to { type, from }.");
        } else if (output instanceof Map<?, ?> outputs) {
            outputs.forEach((outputName, spec) -> {
                if (!INPUT_NAME.matcher(String.valueOf(outputName)).matches()) {
                    problems.add(where + " output '" + outputName + "' must be an identifier (letters, digits, '_').");
                }
                if (!(spec instanceof Map<?, ?> outputSpec) || outputSpec.get("from") == null
                        || String.valueOf(outputSpec.get("from")).isBlank()) {
                    problems.add(where + " output '" + outputName + "' must define from (an expression over"
                            + " {status, headers, body}).");
                }
            });
        }
        // errorWhen, errors, retryOn: the same shape as on an HTTP_CALL step.
        var asStep = new java.util.LinkedHashMap<String, Object>();
        asStep.put("url", "https://connector.invalid");
        for (var field : List.of("errorWhen", "errors", "retryOn")) {
            if (op.get(field) != null) {
                asStep.put(field, op.get(field));
            }
        }
        problems.addAll(HttpCallRules.problems(asStep, where));
    }

    /**
     * Problems with a step's use of an operation: it exists, every required input is given and no input is
     * unknown. {@code connector} is the connector document the reference resolved to, or null when none did.
     */
    public static List<String> useProblems(Map<?, ?> http, Map<?, ?> connector, String where) {
        var problems = new ArrayList<String>();
        var text = http == null ? null : http.get("operation");
        var reference = reference(text == null ? null : String.valueOf(text));
        if (reference == null) {
            return problems; // HttpCallRules reports the malformed reference
        }
        if (connector == null) {
            problems.add(where + " uses connector '" + reference.connector()
                    + (reference.version() == null ? "" : "@" + reference.version())
                    + "', which is not known (no .ecconnector with that id"
                    + (reference.version() == null ? "" : " and version") + ").");
            return problems;
        }
        var operations = connector.get("operations") instanceof Map<?, ?> map ? map : Map.of();
        if (!(operations.get(reference.operation()) instanceof Map<?, ?> operation)) {
            problems.add(where + " uses operation '" + reference.operation() + "', which connector '"
                    + reference.connector() + "' does not define (it has " + operations.keySet().stream()
                    .map(String::valueOf).sorted().toList() + ").");
            return problems;
        }
        var declared = operation.get("input") instanceof Map<?, ?> inputs ? inputs : Map.of();
        var given = http.get("input") instanceof Map<?, ?> inputs ? inputs : Map.of();
        given.keySet().stream().map(String::valueOf).filter(name -> !declared.containsKey(name)).sorted()
                .forEach(name -> problems.add(where + " gives input '" + name + "', which operation '"
                        + reference.connector() + "/" + reference.operation() + "' does not take (it takes "
                        + declared.keySet() + ")."));
        declared.forEach((name, spec) -> {
            boolean required = spec instanceof Map<?, ?> inputSpec && Boolean.TRUE.equals(inputSpec.get("required"));
            var value = given.get(name);
            if (required && (value == null || (value instanceof String s && s.isBlank()))) {
                problems.add(where + " must give input '" + name + "' (operation '" + reference.connector() + "/"
                        + reference.operation() + "' requires it).");
            }
            if (value != null && spec instanceof Map<?, ?> inputSpec && inputSpec.get("type") != null) {
                var mismatch = literalTypeMismatch(String.valueOf(inputSpec.get("type")), value);
                if (mismatch != null) {
                    problems.add(where + " input '" + name + "': " + mismatch);
                }
            }
        });
        if (http.get("output") instanceof Map<?, ?> output && output.values().stream().anyMatch(v -> v == null
                || String.valueOf(v).isBlank())) {
            problems.add(where + " output must map process variables to an output name of the operation or an"
                    + " expression over {status, headers, body}.");
        }
        return problems;
    }

    /** Why a literal (a value with no {@code ${…}}) does not fit an input's type; null when it does or is a template. */
    private static String literalTypeMismatch(String type, Object value) {
        if (value instanceof String text && TemplateSyntax.isTemplate(text)) {
            return null; // rendered at run time
        }
        boolean fits = switch (type) {
            case "string" -> value instanceof String;
            case "number" -> value instanceof Number;
            case "integer" -> value instanceof Number number && number.doubleValue() == Math.rint(number.doubleValue());
            case "boolean" -> value instanceof Boolean;
            case "object" -> value instanceof Map<?, ?>;
            case "array" -> value instanceof Collection<?>;
            default -> true;
        };
        return fits ? null : "expected " + type + ", found " + value.getClass().getSimpleName().toLowerCase()
                + " '" + value + "'.";
    }

    private ConnectorRules() {
    }
}
