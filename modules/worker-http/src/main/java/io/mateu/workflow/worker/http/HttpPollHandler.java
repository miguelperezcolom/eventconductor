package io.mateu.workflow.worker.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.template.Templates;
import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * The built-in {@code http-poll} task: one run of a polling trigger. The engine (the {@code integration-polling}
 * scheduler) renders the trigger's request and dispatches it here, so a poll leaves through the same egress as
 * an {@code HTTP_CALL} — the host guard, connections, auth profiles, stored credentials bound to their hosts,
 * the response cap — and, in kafka mode, from the HTTP worker rather than from the engine's pod.
 *
 * <p>The response is read here, not in the engine: {@code items} (JEXL over {@code {status, headers, body,
 * cursor}}, default {@code body}) must give a list; each item's {@code itemId} template (over {@code {item,
 * cursor}}) gives its stable id; at most {@code maxItems} distinct items are kept (in the order the server gave
 * them), and the {@code cursor} template is evaluated over the kept ones ({@code {items, body, headers, status,
 * cursor}}), so a cursor that advances past what it read never skips what was cut. The reply is one variable,
 * {@value #RESULT_VARIABLE}: {@code {status, items: [{id, data}], cursor, found, truncated}}.
 *
 * <p>A poll that cannot be read — items that are not a list, an item without an id, a template that fails —
 * fails with {@code POLL_ITEMS}, {@code POLL_ITEM_ID} or {@code POLL_CURSOR}; the call's own failures are the
 * {@code HTTP_*} codes of {@link HttpCallHandler#exchange}. The engine backs off and tries again later.
 */
public class HttpPollHandler implements TaskHandler<HttpPollHandler.Input, Map<String, Object>> {

    /** The task id the scheduler dispatches. */
    public static final String TASK = "http-poll";
    /** The task variable the engine renders the poll into. */
    public static final String POLL_VARIABLE = "__poll";
    /** The output variable carrying what the poll found. */
    public static final String RESULT_VARIABLE = "__pollResult";
    /** The most items one poll returns whatever the task asks for. */
    public static final int HARD_MAX_ITEMS = 10_000;

    /** The task variable with the rendered poll; the others are ignored. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record Input(JsonNode __poll) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpCallHandler http;

    public HttpPollHandler(HttpCallHandler http) {
        this.http = http;
    }

    @Override
    public Map<String, Object> handle(Input input, TaskContext context) throws Exception {
        var poll = input == null ? null : input.__poll();
        if (poll == null || !poll.isObject() || !poll.path("request").isObject()) {
            throw new TaskFailure("HTTP_REQUEST", "the task carries no rendered poll", false);
        }
        var itemIdTemplate = text(poll, "itemId");
        if (itemIdTemplate == null) {
            throw new TaskFailure("POLL_ITEM_ID", "the poll has no itemId template", false);
        }
        var previousCursor = text(poll, "previousCursor");
        var maxItems = Math.min(HARD_MAX_ITEMS, Math.max(1, poll.path("maxItems").asInt(500)));

        var response = http.exchange(poll.path("request"), context, "POLL");
        var responseContext = response.context();
        responseContext.put("cursor", previousCursor);

        var itemsExpression = text(poll, "items");
        Object found;
        try {
            found = itemsExpression == null ? responseContext.get("body")
                    : Templates.render("${" + itemsExpression + "}", responseContext);
        } catch (Templates.TemplateException e) {
            throw new TaskFailure("POLL_ITEMS", "items: " + e.getMessage(), false);
        }
        if (found == null) {
            found = List.of();
        }
        if (!(found instanceof Collection<?> list)) {
            throw new TaskFailure("POLL_ITEMS", "items " + (itemsExpression == null ? "(the body)" : "'" + itemsExpression + "'")
                    + " did not give a list but " + kind(found), false);
        }

        var kept = new ArrayList<Map<String, Object>>();
        var keptData = new ArrayList<Object>();
        var ids = new LinkedHashSet<String>();
        var truncated = false;
        var index = 0;
        for (var item : list) {
            var itemContext = new LinkedHashMap<String, Object>();
            itemContext.put("item", item);
            itemContext.put("cursor", previousCursor);
            String id;
            try {
                id = Templates.renderText(itemIdTemplate, itemContext);
            } catch (Templates.TemplateException e) {
                throw new TaskFailure("POLL_ITEM_ID", "itemId of item " + index + ": " + e.getMessage(), false);
            }
            if (id == null || id.isBlank()) {
                throw new TaskFailure("POLL_ITEM_ID", "itemId '" + itemIdTemplate + "' gave no id for item " + index
                        + " — every item needs a stable id", false);
            }
            index++;
            if (!ids.add(id)) {
                continue; // the same item twice in one answer: once is enough
            }
            if (kept.size() >= maxItems) {
                truncated = true;
                break;
            }
            var entry = new LinkedHashMap<String, Object>();
            entry.put("id", id);
            entry.put("data", item);
            kept.add(entry);
            keptData.add(item);
        }

        String cursor = previousCursor;
        var cursorTemplate = text(poll, "cursor");
        if (cursorTemplate != null) {
            var cursorContext = new LinkedHashMap<>(responseContext);
            cursorContext.put("items", keptData);
            try {
                var rendered = Templates.renderText(cursorTemplate, cursorContext);
                if (rendered != null && !rendered.isBlank()) {
                    cursor = rendered;
                }
            } catch (Templates.TemplateException e) {
                // Nothing new is no reason to fail: a cursor computed over the items keeps its value.
                if (!keptData.isEmpty()) {
                    throw new TaskFailure("POLL_CURSOR", "cursor: " + e.getMessage(), false);
                }
            }
        }

        var result = new LinkedHashMap<String, Object>();
        result.put("status", response.status());
        result.put("items", kept);
        result.put("cursor", cursor);
        result.put("found", list.size());
        result.put("truncated", truncated);
        try {
            return Map.of(RESULT_VARIABLE, JSON.writeValueAsString(result));
        } catch (JsonProcessingException e) {
            throw new TaskFailure("POLL_ITEMS", "the items are not representable as JSON", false);
        }
    }

    private static String kind(Object value) {
        if (value instanceof Map<?, ?>) {
            return "an object";
        }
        return value instanceof String ? "a text" : value.getClass().getSimpleName();
    }

    private static String text(JsonNode node, String field) {
        var value = node.path(field);
        return value.isMissingNode() || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }
}
