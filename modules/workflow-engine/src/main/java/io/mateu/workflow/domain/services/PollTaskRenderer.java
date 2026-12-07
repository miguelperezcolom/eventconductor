package io.mateu.workflow.domain.services;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.domain.aggregates.PollTrigger;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Renders a polling trigger's run into the {@code __poll} task variable the {@code http-poll@1} worker executes:
 * the request — rendered here, as an {@code HTTP_CALL}'s is in the engine ({@link HttpRequestRenderer#request}, so a
 * connector operation's inputs and response rules work as they do on a step), over {@code {cursor, lastRunAt, now}}
 * — and what the worker needs to read the response ({@code items}, {@code itemId}, {@code cursor} templates, the
 * previous cursor, the item cap). It carries no secret: the names of a connection, an auth profile or a stored
 * credential, and inline credentials only as {@code ${secret:…}} references, which the worker resolves. Used by
 * the {@code integration-polling} scheduler and by "try a step" (trying a poll's call).
 */
public final class PollTaskRenderer {

    /** The task variable holding the rendered poll. */
    public static final String VARIABLE = "__poll";
    /** The taskId the built-in HTTP worker serves for a poll. */
    public static final String TASK_ID = "http-poll@1";

    private static final ObjectMapper JSON = new ObjectMapper();

    private PollTaskRenderer() {
    }

    /** What a poll's request templates are rendered over: {@code cursor}, {@code lastRunAt} and {@code now}. */
    public static Map<String, Object> context(String cursor, java.time.Instant lastRunAt, java.time.Instant now) {
        var context = new LinkedHashMap<String, Object>();
        context.put("cursor", cursor);
        context.put("lastRunAt", lastRunAt == null ? null : lastRunAt.toString());
        context.put("now", now.toString());
        return context;
    }

    public static String render(PollTrigger poll, Map<String, Object> context, String previousCursor, int maxItems) {
        // The same rendering as an HTTP_CALL step's (a connector operation's inputs first, then the request over
        // them), without what a poll does not take: output (items/itemId/cursor read the response) and retries
        // (a failed poll is tried again at its next run, with back-off).
        var request = HttpRequestRenderer.request(poll.http(), context);
        request.remove("output");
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
}
