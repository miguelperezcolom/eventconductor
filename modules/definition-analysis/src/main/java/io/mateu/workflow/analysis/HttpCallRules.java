package io.mateu.workflow.analysis;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The structural rules of an {@code HTTP_CALL} step's {@code http} block, on its generic (parsed
 * JSON/YAML) form — shared, as code, by the engine and the Maven plugin. The template expressions in
 * it are checked separately, by whoever holds a JEXL engine.
 */
public final class HttpCallRules {

    public static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD");
    public static final Set<String> CREDENTIAL_FIELDS = Set.of("token", "password", "value", "clientSecret", "client-secret");
    public static final Pattern SECRET_REFERENCE = Pattern.compile("^\\$\\{secret:[A-Za-z0-9_.-]+}$");
    /** A stored credential's name, as {@code auth: { credential: NAME }} gives it. */
    public static final Pattern CREDENTIAL_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}");
    private static final Pattern RETRY_ON = Pattern.compile("4xx|5xx|io|[1-5][0-9][0-9]");
    /** A connector operation reference: {@code <connector>[@<version>]/<operation>}. */
    public static final Pattern OPERATION_REFERENCE =
            Pattern.compile("([a-z0-9][a-z0-9_.-]*)(?:@([1-9][0-9]*))?/([A-Za-z0-9][A-Za-z0-9_.-]*)");
    /** A named error: it becomes the failure's code, so a catch or an incident can tell it apart. */
    public static final Pattern ERROR_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,99}");
    /** What a stored credential's material may be, as {@code auth: { credential, accepts }} lists it. */
    public static final Set<String> MATERIAL_TYPES = Set.of("basic", "bearer", "api-key");
    /** The request fields a connector operation defines: a step that names an operation does not set them. */
    public static final List<String> OPERATION_FIELDS = List.of("method", "url", "path", "query", "headers", "body",
            "bodyTemplate");

    /**
     * Problems with an http block as the engine runs it; {@code http} is the block as a map (null when absent).
     * A step that names a connector {@code operation} must have been expanded by then (the connectors module
     * does it on import).
     */
    public static List<String> problems(Map<?, ?> http, String where) {
        return problems(http, where, false);
    }

    /**
     * The same, on a definition as written: with {@code sourceForm}, a step that names a connector
     * {@code operation} and is not expanded yet is checked as such — the operation itself, its inputs, is the
     * connector's business ({@link ConnectorRules#useProblems}).
     */
    public static List<String> problems(Map<?, ?> http, String where, boolean sourceForm) {
        var problems = new ArrayList<String>();
        if (http == null) {
            problems.add(where + " must define an http block.");
            return problems;
        }
        commonProblems(http, where, problems);
        if (set(http.get("openapi")) || set(http.get("operationId"))) {
            if (!set(http.get("openapi"))) {
                problems.add(where + " operationId is only for an openapi operation: name the document in openapi.");
            } else if (!set(http.get("operationId"))) {
                problems.add(where + " openapi '" + http.get("openapi") + "' needs the operationId to call.");
            }
            if (set(http.get("operation"))) {
                problems.add(where + " names both a connector operation and an openapi operation: keep one.");
            }
        }
        if (isUnexpandedOpenApi(http)) {
            for (var field : OPERATION_FIELDS) {
                if (http.get(field) != null) {
                    problems.add(where + " calls openapi operation '" + http.get("operationId") + "', which defines "
                            + field + ": remove it from the step.");
                }
            }
            if (http.get("input") != null && !(http.get("input") instanceof Map<?, ?>)) {
                problems.add(where + " input must be a map of the operation's parameter and body names to values (templates).");
            }
            if (!sourceForm) {
                problems.add(where + " calls openapi operation '" + http.get("operationId") + "' of " + http.get("openapi")
                        + ", which was not expanded: put integration-connectors on the engine's classpath (openapi"
                        + " operations are expanded into the request when the definition is imported).");
            }
            return problems;
        }
        if (isUnexpandedOperation(http)) {
            var operation = String.valueOf(http.get("operation"));
            if (!OPERATION_REFERENCE.matcher(operation).matches()) {
                problems.add(where + " operation '" + operation + "' is not <connector>[@<version>]/<operation>.");
            }
            for (var field : OPERATION_FIELDS) {
                if (http.get(field) != null) {
                    problems.add(where + " names connector operation '" + operation + "', which defines " + field
                            + ": remove it from the step.");
                }
            }
            if (http.get("input") != null && !(http.get("input") instanceof Map<?, ?>)) {
                problems.add(where + " input must be a map of the operation's input names to values (templates).");
            }
            if (!sourceForm) {
                problems.add(where + " names connector operation '" + operation + "', which was not expanded: put"
                        + " integration-connectors and the connector on the engine's classpath (connectors are"
                        + " expanded into the request when the definition is imported).");
            }
            return problems;
        }
        var method = http.get("method") == null ? "GET" : String.valueOf(http.get("method")).toUpperCase();
        if (!METHODS.contains(method)) {
            problems.add(where + " method '" + http.get("method") + "' is not one of " + METHODS + ".");
        }
        boolean hasConnection = set(http.get("connection"));
        boolean hasUrl = set(http.get("url"));
        if (hasConnection == hasUrl) {
            problems.add(where + " must define exactly one of connection and url.");
        }
        if (hasUrl && set(http.get("path"))) {
            problems.add(where + " path is only for a connection; put it in the url.");
        }
        if (http.get("input") != null && !(http.get("input") instanceof Map<?, ?>)) {
            problems.add(where + " input must be a map of names to values (templates).");
        }
        if (http.get("body") != null && http.get("bodyTemplate") != null) {
            problems.add(where + " declares both body and bodyTemplate.");
        }
        if (http.get("retryOn") instanceof Collection<?> retryOn) {
            for (var retry : retryOn) {
                if (!RETRY_ON.matcher(String.valueOf(retry)).matches()) {
                    problems.add(where + " retryOn value '" + retry + "' is not 4xx, 5xx, io or a status code.");
                }
            }
        }
        return problems;
    }

    /** What holds for every http block, expanded or not: secrets, auth and named errors. */
    private static void commonProblems(Map<?, ?> http, String where, List<String> problems) {
        for (var field : List.of("url", "path", "query", "headers", "body", "bodyTemplate", "input")) {
            var value = http.get(field);
            if (value != null && String.valueOf(value).contains("${secret:")) {
                problems.add(where + ": ${secret:…} is only allowed in an inline auth block's credentials (found in " + field + ").");
            }
        }
        var auth = http.get("auth");
        if (auth instanceof Map<?, ?> named && named.containsKey("credential")) {
            // A credential from the store: a name, nothing else beside it — the store holds the type,
            // the secrets and the hosts it may go to.
            var credential = named.get("credential");
            if (credential == null || !CREDENTIAL_NAME.matcher(String.valueOf(credential)).matches()) {
                problems.add(where + " auth.credential must be a credential's name (letters, digits, '.', '_', '-'),"
                        + " not '" + credential + "'.");
            }
            var others = named.keySet().stream().map(String::valueOf)
                    .filter(key -> !"credential".equals(key) && !"accepts".equals(key)).sorted().toList();
            if (!others.isEmpty()) {
                problems.add(where + " auth with a credential takes nothing else but accepts (found "
                        + String.join(", ", others) + ").");
            }
            var accepts = named.get("accepts");
            if (accepts != null && (!(accepts instanceof Collection<?> types) || types.isEmpty()
                    || !types.stream().map(String::valueOf).allMatch(MATERIAL_TYPES::contains))) {
                problems.add(where + " auth.accepts must list credential types among " + MATERIAL_TYPES
                        + " (found " + accepts + ").");
            }
        } else if (auth instanceof Map<?, ?> inline) {
            inline.forEach((key, value) -> {
                if (CREDENTIAL_FIELDS.contains(String.valueOf(key))
                        && (value == null || !SECRET_REFERENCE.matcher(String.valueOf(value)).matches())) {
                    problems.add(where + " auth." + key + " must be a ${secret:NAME} reference — never a literal"
                            + " credential in a definition.");
                }
            });
        } else if (auth != null && !(auth instanceof String)) {
            problems.add(where + " auth must be a profile name, { credential: NAME } or an inline block.");
        }
        var errorWhen = http.get("errorWhen");
        if (errorWhen != null && (!(errorWhen instanceof String text) || text.isBlank())) {
            problems.add(where + " errorWhen must be an expression over {status, headers, body}.");
        }
        var errors = http.get("errors");
        if (errors != null) {
            if (!(errors instanceof Map<?, ?> named)) {
                problems.add(where + " errors must map an error name to { when, retryable }.");
            } else {
                named.forEach((name, error) -> {
                    if (!ERROR_NAME.matcher(String.valueOf(name)).matches()) {
                        problems.add(where + " error name '" + name + "' must be letters, digits, '.', '_' or '-'"
                                + " (it becomes the failure's code).");
                    }
                    if (!(error instanceof Map<?, ?> rule) || rule.get("when") == null
                            || String.valueOf(rule.get("when")).isBlank()) {
                        problems.add(where + " errors." + name + " must define when (an expression over"
                                + " {status, headers, body}).");
                    } else if (rule.get("retryable") != null && !(rule.get("retryable") instanceof Boolean)) {
                        problems.add(where + " errors." + name + ".retryable must be true or false.");
                    }
                });
            }
        }
    }

    /** A step that names an OpenAPI operation ({@code openapi} + {@code operationId}) not expanded into a request yet. */
    public static boolean isUnexpandedOpenApi(Map<?, ?> http) {
        return http != null && set(http.get("openapi")) && !set(http.get("url")) && !set(http.get("path"));
    }

    /** A step that names a connector operation and has not been expanded into a request yet. */
    public static boolean isUnexpandedOperation(Map<?, ?> http) {
        return http != null && set(http.get("operation")) && !set(http.get("url")) && !set(http.get("path"));
    }

    private static boolean set(Object value) {
        return value != null && !String.valueOf(value).isBlank();
    }

    private HttpCallRules() {
    }
}
