package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/**
 * The {@code poll} block of a polling trigger: for a system that cannot push, every {@code every} the
 * request in {@code http} is made — by the HTTP worker, as task {@code http-poll@1}, never by the engine
 * itself — its response is read into a list of {@code items}, and every item whose {@code itemId} has not
 * been seen before is handed to the trigger as an event ({@code data} = the item), which starts a process
 * through the trigger's usual filter, business key and variables. Run by the opt-in
 * {@code integration-polling} module; without it a polling trigger is valid and inert.
 *
 * <p>The request's templates are rendered when the poll is due, over {@code cursor} (what the previous poll's
 * {@code cursor} template gave; null on the first), {@code lastRunAt} and {@code now} (ISO-8601 instants).
 *
 * @param every    ISO-8601 duration between two polls ({@code PT5M}); at least ten seconds
 * @param http     the request, as an {@code HTTP_CALL}'s {@code http} block (connection or url, auth incl.
 *                 {@code { credential: NAME }}, query, headers, body), or a connector {@code operation} with its
 *                 {@code input} (expanded on import, as a step's is) — without {@code output} or {@code retryOn}
 * @param items    JEXL over {@code {status, headers, body, cursor}} giving the list of items; null means
 *                 {@code body} (a response that is a JSON array)
 * @param itemId   template over {@code {item, cursor}} giving an item's stable id — what makes it seen
 * @param cursor   optional template over {@code {items, body, headers, status, cursor}} giving the cursor the
 *                 next poll renders its request with (e.g. {@code ${max(items, i -> i.updatedAt)}})
 * @param initial  {@code skip} (default: the first poll records what is there and starts nothing) or
 *                 {@code start} (the first poll processes the backlog)
 * @param maxItems the most items one poll hands over (default and ceiling {@code workflow.poll.max-items})
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"every", "http", "items", "itemId", "cursor", "initial", "maxItems"})
public record PollTrigger(String every, HttpCall http, String items, String itemId, String cursor, String initial,
                          Integer maxItems) {

    public PollTrigger {
        every = every == null || every.isBlank() ? null : every.trim();
        items = items == null || items.isBlank() ? null : items;
        cursor = cursor == null || cursor.isBlank() ? null : cursor;
        initial = initial == null || initial.isBlank() ? null : initial.trim();
    }

    /** The same poll with another request (a connector operation expanded on import). */
    public PollTrigger withHttp(HttpCall newHttp) {
        return new PollTrigger(every, newHttp, items, itemId, cursor, initial, maxItems);
    }

    /** Whether the first poll processes what is already there ({@code initial: start}). */
    public boolean startsBacklog() {
        return "start".equals(initial);
    }

    /** {@code every} as a duration, or null when it is not one (a definition that loaded never has that). */
    public java.time.Duration interval() {
        return io.mateu.workflow.analysis.PollTriggerRules.duration(every);
    }
}
