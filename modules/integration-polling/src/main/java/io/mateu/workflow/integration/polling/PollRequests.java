package io.mateu.workflow.integration.polling;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.domain.aggregates.PollTrigger;
import io.mateu.workflow.template.Templates;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Renders a polling trigger's run into the {@code __poll} task variable the {@code http-poll@1} worker executes:
 * the request — rendered here, as an {@code HTTP_CALL}'s is in the engine, over {@code {cursor, lastRunAt, now}}
 * — and what the worker needs to read the response ({@code items}, {@code itemId}, {@code cursor} templates, the
 * previous cursor, the item cap). It carries no secret: the names of a connection, an auth profile or a stored
 * credential, and inline credentials only as {@code ${secret:…}} references, which the worker resolves.
 */
final class PollRequests {

    static final String VARIABLE = "__poll";
    static final String TASK_ID = "http-poll@1";

    private static final ObjectMapper JSON = new ObjectMapper();

    private PollRequests() {
    }

    static String render(PollTrigger poll, Map<String, Object> context, String previousCursor, int maxItems) {
        var http = poll.http();
        var request = new LinkedHashMap<String, Object>();
        request.put("method", http.method() == null ? "GET" : http.method().toUpperCase());
        request.put("connection", http.connection());
        request.put("url", http.url() == null ? null : Templates.renderText(http.url(), context));
        request.put("path", http.path() == null ? null : Templates.renderText(http.path(), context));
        request.put("query", renderValues(http.query(), context));
        request.put("headers", renderValues(http.headers(), context));
        if (http.body() != null) {
            request.put("body", Templates.renderJson(http.body(), context));
            request.put("bodyKind", "json");
        } else if (http.bodyTemplate() != null) {
            request.put("body", Templates.renderText(http.bodyTemplate(), context));
            request.put("bodyKind", "text");
        }
        request.put("successStatus", http.successStatus());
        request.put("auth", http.auth());
        request.put("retryOn", java.util.List.of());
        var task = new LinkedHashMap<String, Object>();
        task.put("request", request);
        task.put("items", poll.items());
        task.put("itemId", poll.itemId());
        task.put("cursor", poll.cursor());
        task.put("previousCursor", previousCursor);
        task.put("maxItems", poll.maxItems() == null ? maxItems : Math.min(poll.maxItems(), maxItems));
        try {
            return JSON.writeValueAsString(task);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("The poll is not representable as JSON", e);
        }
    }

    private static Map<String, String> renderValues(Map<String, String> values, Map<String, Object> context) {
        if (values == null) {
            return null;
        }
        var rendered = new LinkedHashMap<String, String>();
        values.forEach((name, value) -> rendered.put(name, Templates.renderText(value, context)));
        return rendered;
    }
}
