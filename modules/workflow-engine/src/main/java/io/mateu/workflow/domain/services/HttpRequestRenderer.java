package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.HttpCall;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.template.Templates;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Renders an HTTP_CALL step's request from the process state — in the engine, with the same template
 * code validation uses — into the task variable the {@code http-call} worker executes. It carries
 * no secret: only the <em>names</em> of the connection and auth profile, and an inline auth block
 * whose credentials are references the worker resolves at call time.
 */
public final class HttpRequestRenderer {

    /** The task variable holding the rendered request. */
    public static final String REQUEST_VARIABLE = "__http";
    /** The taskId the built-in worker serves. */
    public static final String TASK_ID = "http-call@1";
    /** The default Kafka topic for HTTP calls (a step's {@code topic} overrides it). */
    public static final String DEFAULT_TOPIC = "http-calls";

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    public static String render(Step step, Process process, String stepExecutionId) {
        return render(step, process, stepExecutionId, null);
    }

    /** The same, rendered with a forEach iteration's typed scope laid over the variables. */
    public static String render(Step step, Process process, String stepExecutionId, Map<String, Object> scope) {
        var http = step.http();
        if (http == null) {
            throw new IllegalArgumentException("HTTP_CALL step '" + step.id() + "' has no http block.");
        }
        var request = request(http, TemplateContext.of(process, step, stepExecutionId, scope));
        request.put("retryOn", http.retryOn() == null ? List.of("5xx", "io") : http.retryOn());
        request.put("idempotencyKey", stepExecutionId);
        try {
            return JSON.writeValueAsString(request);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("The HTTP request is not representable as JSON", e);
        }
    }

    /**
     * An http block rendered over {@code context} into the request the worker makes — method, connection or url,
     * path, query, headers, body, success status, output, auth, response rules and the operation it came from —
     * without {@code retryOn} and {@code idempotencyKey}, which belong to the caller (a step's retry policy, a
     * poll's back-off). Shared by HTTP_CALL steps and polling triggers, so a connector operation's inputs are
     * rendered the same way for both.
     */
    public static Map<String, Object> request(HttpCall http, Map<String, Object> context) {
        // With inputs (a connector operation's expansion), the inputs are rendered from the process first and
        // the request's templates see them and nothing else: the operation's templates cannot reach a process
        // variable that happens to share an input's name, and an input left out reads as null.
        boolean withInputs = http.input() != null;
        if (withInputs) {
            context = renderInputs(http.input(), context);
        }
        var request = new LinkedHashMap<String, Object>();
        request.put("method", http.method() == null ? "GET" : http.method().toUpperCase());
        request.put("connection", http.connection());
        // Not renderText: a value interpolated into an address is percent-encoded, so it stays one segment (or one
        // query value) of the address the definition wrote and cannot become a different one. See Templates.
        request.put("url", http.url() == null ? null : Templates.renderUrl(http.url(), context));
        request.put("path", http.path() == null ? null : Templates.renderPath(http.path(), context));
        request.put("query", renderValues(http.query(), context, withInputs));
        request.put("headers", renderValues(http.headers(), context, withInputs));
        if (http.body() != null) {
            var body = Templates.render(http.body(), context);
            request.put("body", json(withInputs ? withoutNulls(body) : body));
            request.put("bodyKind", "json");
        } else if (http.bodyTemplate() != null) {
            request.put("body", Templates.renderText(http.bodyTemplate(), context));
            request.put("bodyKind", "text");
        }
        request.put("successStatus", http.successStatus());
        request.put("output", http.output());
        request.put("auth", http.auth());
        if (http.errorWhen() != null && !http.errorWhen().isBlank()) {
            request.put("errorWhen", http.errorWhen());
        }
        if (http.errors() != null && !http.errors().isEmpty()) {
            request.put("errors", http.errors());
        }
        if (http.operation() != null) {
            request.put("operation", http.operation());
        }
        return request;
    }

    private static Map<String, Object> renderInputs(Map<String, Object> inputs, Map<String, Object> processContext) {
        var rendered = new LinkedHashMap<String, Object>();  // in declared order, like everything that reaches a body
        inputs.forEach((name, template) -> rendered.put(name, Templates.render(template, processContext)));
        return rendered;
    }

    private static Map<String, String> renderValues(Map<String, String> values, Map<String, Object> context,
                                                    boolean dropEmpty) {
        if (values == null) {
            return null;
        }
        var rendered = new LinkedHashMap<String, String>();
        values.forEach((name, value) -> {
            var text = Templates.renderText(value, context);
            if (!dropEmpty || (text != null && !text.isEmpty())) {
                rendered.put(name, text);
            }
        });
        return rendered;
    }

    /** A rendered body without the members whose value is null — an optional input that was not given. */
    private static Object withoutNulls(Object value) {
        if (value instanceof Map<?, ?> map) {
            var kept = new LinkedHashMap<String, Object>();
            map.forEach((key, member) -> {
                if (member != null) {
                    kept.put(String.valueOf(key), withoutNulls(member));
                }
            });
            return kept;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(HttpRequestRenderer::withoutNulls).toList();
        }
        return value;
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new Templates.TemplateException("The rendered template is not representable as JSON", e);
        }
    }

    /** Definition errors of an http block: the shared structural rules, then every template expression. */
    public static List<String> problems(Step step) {
        var where = "HTTP_CALL step '" + step.id() + "'";
        var http = step.http();
        @SuppressWarnings("unchecked")
        var asMap = http == null ? null : (Map<String, Object>) JSON.convertValue(http, Map.class);
        var problems = new ArrayList<>(io.mateu.workflow.analysis.HttpCallRules.problems(asMap, where));
        if (http == null) {
            return problems;
        }
        checkTemplate(http.url(), where + " http.url", problems);
        checkTemplate(http.path(), where + " http.path", problems);
        checkTemplate(http.query(), where + " http.query", problems);
        checkTemplate(http.headers(), where + " http.headers", problems);
        checkTemplate(http.body(), where + " http.body", problems);
        checkTemplate(http.bodyTemplate(), where + " http.bodyTemplate", problems);
        if (http.output() != null) {
            http.output().forEach((variable, expression) ->
                    checkTemplate("${" + expression + "}", where + " http.output." + variable, problems));
        }
        if (http.input() != null) {
            http.input().forEach((name, template) -> checkTemplate(template, where + " http.input." + name, problems));
        }
        if (http.errorWhen() != null) {
            problems.addAll(Templates.expressionProblems(http.errorWhen(), where + " http.errorWhen"));
        }
        if (http.errors() != null) {
            http.errors().forEach((name, error) -> {
                if (error != null) {
                    problems.addAll(Templates.expressionProblems(error.when(), where + " http.errors." + name + ".when"));
                }
            });
        }
        return problems;
    }

    private static void checkTemplate(Object template, String where, List<String> problems) {
        // Secret references are the worker's to resolve; they are not expressions to parse here (the
        // structural rules already confined them to inline auth credentials).
        if (template != null && !String.valueOf(template).contains("${secret:")) {
            problems.addAll(Templates.problems(template, where));
        }
    }

    private HttpRequestRenderer() {
    }
}
