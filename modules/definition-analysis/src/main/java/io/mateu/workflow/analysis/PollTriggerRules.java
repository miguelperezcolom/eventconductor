package io.mateu.workflow.analysis;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The structural rules of a polling trigger — a definition trigger with a {@code poll} block instead of a
 * destination and type: every {@code every}, an HTTP request is made (by the HTTP worker, task
 * {@code http-poll@1}), the response is turned into a list of items and each item not seen before starts a
 * process. Shared, as code, by the engine and the Maven plugin; the template expressions inside are checked
 * separately, by whoever holds a JEXL engine.
 *
 * <ul>
 *   <li>{@code id} is required: the poll's cursor, seen items and back-off are kept under it.</li>
 *   <li>{@code destination} and {@code type} are not allowed beside {@code poll} — a trigger is fed either by
 *       the events of a destination or by its own poll.</li>
 *   <li>{@code every}: an ISO-8601 duration of at least {@link #MIN_EVERY}.</li>
 *   <li>{@code http}: the {@code HTTP_CALL} request block ({@link HttpCallRules}) — or a connector
 *       {@code operation} with its {@code input}, expanded on import — without {@code output}
 *       and {@code retryOn} — a poll reads its response with {@code items} / {@code itemId} / {@code cursor},
 *       and a failed poll is always retried, with back-off.</li>
 *   <li>{@code itemId} is required: a template over {@code item} giving each item's stable id (what makes
 *       an item seen).</li>
 *   <li>{@code initial}: {@code skip} (default — the first poll records what is there without starting
 *       anything) or {@code start} (the first poll processes the backlog).</li>
 *   <li>{@code maxItems}: 1 to {@link #MAX_ITEMS}.</li>
 * </ul>
 */
public final class PollTriggerRules {

    /** The shortest interval between two polls of one trigger. */
    public static final Duration MIN_EVERY = Duration.ofSeconds(10);
    /** The most items one poll may hand over (the engine caps it further with {@code workflow.poll.max-items}). */
    public static final int MAX_ITEMS = 10_000;
    /** What {@code initial} may say. */
    public static final Set<String> INITIAL = Set.of("skip", "start");
    /** The members a poll block may have. */
    public static final Set<String> FIELDS = Set.of("every", "http", "items", "itemId", "cursor", "initial", "maxItems");

    private PollTriggerRules() {
    }

    /**
     * What is wrong with one polling trigger, each message prefixed with {@code where}; empty means valid.
     *
     * @param id          the trigger's declared id
     * @param destination the trigger's destination (must be absent)
     * @param type        the trigger's type (must be absent)
     * @param poll        the poll block as a map (parsed JSON/YAML)
     */
    public static List<String> violations(String id, String destination, String type, Map<?, ?> poll, String where) {
        return violations(id, destination, type, poll, where, false);
    }

    /**
     * The same, on a definition as written: with {@code sourceForm}, a {@code poll.http} that names a connector
     * {@code operation} and is not expanded yet is checked as such ({@link HttpCallRules#problems(Map, String, boolean)});
     * the operation and its inputs are the connector's business ({@link ConnectorRules#useProblems}).
     */
    public static List<String> violations(String id, String destination, String type, Map<?, ?> poll, String where,
                                          boolean sourceForm) {
        var violations = new ArrayList<String>();
        var prefix = where == null || where.isBlank() ? "" : where + ": ";
        if (id == null || id.isBlank()) {
            violations.add(prefix + "a polling trigger needs an id (its cursor and the items it has seen are kept under it)");
        } else if (!EventTriggerRules.isValidId(id)) {
            violations.add(prefix + "'" + id + "' is not a valid trigger id (letters, digits, '.', '_' and '-',"
                    + " starting with a letter or digit, at most " + EventTriggerRules.MAX_ID_LENGTH + " characters)");
        }
        if (set(destination) || set(type)) {
            violations.add(prefix + "a polling trigger takes no destination or type: it is fed by its own poll, not by"
                    + " the events of a destination");
        }
        if (poll == null) {
            violations.add(prefix + "poll must be a block (every, http, items, itemId…)");
            return violations;
        }
        for (var key : poll.keySet()) {
            if (!FIELDS.contains(String.valueOf(key))) {
                violations.add(prefix + "poll." + key + " is not a poll field (" + String.join(", ", FIELDS.stream().sorted().toList()) + ")");
            }
        }
        var every = poll.get("every");
        if (!set(every)) {
            violations.add(prefix + "poll.every is required (an ISO-8601 duration, e.g. PT5M)");
        } else {
            var parsed = duration(String.valueOf(every));
            if (parsed == null) {
                violations.add(prefix + "poll.every '" + every + "' is not an ISO-8601 duration (e.g. PT5M, PT1H)");
            } else if (parsed.compareTo(MIN_EVERY) < 0) {
                violations.add(prefix + "poll.every " + every + " is shorter than " + MIN_EVERY + ", the shortest poll interval");
            }
        }
        var http = poll.get("http");
        if (http instanceof Map<?, ?> request) {
            violations.addAll(HttpCallRules.problems(request, prefix + "poll.http", sourceForm));
            if (request.get("output") != null) {
                violations.add(prefix + "poll.http.output is not read by a poll: the response is read with poll.items,"
                        + " poll.itemId and poll.cursor");
            }
            if (request.get("retryOn") != null) {
                violations.add(prefix + "poll.http.retryOn does not apply to a poll: a failed poll is always tried again"
                        + " at its next run, with back-off");
            }
        } else {
            violations.add(prefix + "poll.http is required (the request to make, as an HTTP_CALL's http block)");
        }
        if (!set(poll.get("itemId"))) {
            violations.add(prefix + "poll.itemId is required: a template over item giving its stable id (e.g. \"${item.id}\"),"
                    + " which is how an item already seen is not started again");
        }
        var initial = poll.get("initial");
        if (initial != null && !INITIAL.contains(String.valueOf(initial))) {
            violations.add(prefix + "poll.initial '" + initial + "' is not skip or start");
        }
        var maxItems = poll.get("maxItems");
        if (maxItems != null) {
            int value;
            try {
                value = Integer.parseInt(String.valueOf(maxItems));
            } catch (NumberFormatException e) {
                value = -1;
            }
            if (value < 1 || value > MAX_ITEMS) {
                violations.add(prefix + "poll.maxItems must be between 1 and " + MAX_ITEMS + " (found " + maxItems + ")");
            }
        }
        return violations;
    }

    /** {@code every} as a duration, or null when it is not an ISO-8601 duration. */
    public static Duration duration(String every) {
        if (every == null || every.isBlank()) {
            return null;
        }
        try {
            return Duration.parse(every.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static boolean set(Object value) {
        return value != null && !String.valueOf(value).isBlank();
    }
}
