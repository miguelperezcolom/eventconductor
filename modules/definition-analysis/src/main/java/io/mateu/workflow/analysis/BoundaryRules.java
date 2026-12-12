package io.mateu.workflow.analysis;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules of a scope's {@code boundary:} handlers, shared as code by the engine (on import) and the Maven
 * plugin (at build), so both refuse the same definitions with the same words.
 *
 * <pre>{@code
 * - id: reservar
 *   type: PROCESS
 *   steps: [...]                     # the scope: an inline body, or childWorkflowDefinitionId
 *   boundary:
 *     - timer: PT2H                  # interrupting by default
 *       compensate: true             # roll back what the scope completed
 *       goTo: avisar-retraso
 *     - timer: PT30M
 *       interrupting: false
 *       repeat: true                 # every 30 minutes while the scope runs
 *       goTo: recordar
 *     - message: {name: cancelar-reserva, correlation: "${bookingId}"}
 *       goTo: cancelar
 *     - onEvent: {destination: hotel-events, type: booking.cancelled, correlationKey: "${data.bookingId}"}
 *       message: {correlation: "${bookingId}"}
 *       goTo: cancelar
 *     - error: [SIN_DISPONIBILIDAD, HTTP_409]
 *       goTo: alternativas
 * }</pre>
 *
 * <ul>
 *   <li>Only on PROCESS steps: the scope is the step's child process.</li>
 *   <li>Each boundary has exactly one trigger: {@code timer} (an ISO-8601 duration or milliseconds) or
 *       {@code until} (a moment); {@code message}; {@code onEvent} (optionally with {@code message.correlation});
 *       {@code error} (codes, or {@code *}).</li>
 *   <li>{@code goTo} names another step of the same definition, not the scope itself.</li>
 *   <li>{@code id}s, when given, are letters, digits, {@code -} and {@code _}, unique within the scope.</li>
 *   <li>An error boundary is always interrupting and does not take {@code repeat} or {@code compensate} (a
 *       scope that failed has already rolled itself back). {@code repeat} needs a non-interrupting
 *       {@code timer} duration; {@code compensate} an interrupting timer, message or event boundary.</li>
 *   <li>A message boundary names its message; an event boundary the destination and type of the event.
 *       {@code message.correlation} is what the key must equal, the process's business key when left out.</li>
 * </ul>
 */
public final class BoundaryRules {

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern CODE = Pattern.compile("\\*|[A-Z][A-Z0-9_.-]*");

    private BoundaryRules() {
    }

    /**
     * @param stepId   the scope's id
     * @param type     the scope's type name
     * @param boundary the step's {@code boundary} as plain values (a list of maps), or null
     * @param stepIds  every step id of the definition
     */
    public static List<String> violations(String stepId, String type, Object boundary, Collection<String> stepIds) {
        var violations = new ArrayList<String>();
        if (boundary == null) {
            return violations;
        }
        var where = "Step '" + stepId + "'";
        if (!"PROCESS".equals(type)) {
            violations.add(where + ": boundary applies to PROCESS steps (the scope is the step's child process:"
                    + " give it an inline body with steps, or a childWorkflowDefinitionId)");
            return violations;
        }
        if (!(boundary instanceof List<?> list)) {
            violations.add(where + ": boundary is a list of handlers");
            return violations;
        }
        var ids = new HashSet<String>();
        for (int i = 0; i < list.size(); i++) {
            var at = where + " boundary[" + i + "]";
            if (!(list.get(i) instanceof Map<?, ?> handler)) {
                violations.add(at + ": a handler is a map (timer, message, onEvent or error, and goTo)");
                continue;
            }
            var id = text(handler.get("id"));
            if (id != null) {
                if (!ID.matcher(id).matches()) {
                    violations.add(at + ": id '" + id + "' must be letters, digits, '-' and '_'");
                }
                at = where + " boundary '" + id + "'";
            }
            var effectiveId = id != null ? id : "boundary-" + (i + 1);
            if (!ids.add(effectiveId)) {
                violations.add(at + ": duplicate boundary id '" + effectiveId + "'");
            }
            boolean timer = present(handler.get("timer")) || present(handler.get("until"));
            boolean message = handler.get("message") != null;
            boolean event = handler.get("onEvent") != null;
            boolean error = present(handler.get("error"));
            int triggers = (timer ? 1 : 0) + (message || event ? 1 : 0) + (error ? 1 : 0);
            if (present(handler.get("timer")) && present(handler.get("until"))) {
                violations.add(at + ": give timer (a duration) or until (a moment), not both");
            }
            if (triggers != 1) {
                violations.add(at + (triggers == 0
                        ? ": needs a trigger: timer, until, message, onEvent or error"
                        : ": has more than one trigger; give one of timer/until, message/onEvent, error"));
                continue;
            }
            var goTo = text(handler.get("goTo"));
            if (goTo == null) {
                violations.add(at + ": goTo names the step the flow continues at");
            } else if (goTo.equals(stepId)) {
                violations.add(at + ": goTo cannot be the scope itself");
            } else if (stepIds != null && !stepIds.contains(goTo)) {
                violations.add(at + ": goTo '" + goTo + "' is not a step of this workflow");
            }
            boolean interrupting = !Boolean.FALSE.equals(bool(handler.get("interrupting")));
            boolean repeat = Boolean.TRUE.equals(bool(handler.get("repeat")));
            boolean compensate = Boolean.TRUE.equals(bool(handler.get("compensate")));
            if (timer) {
                var duration = handler.get("timer");
                if (present(duration) && !validDuration(duration)) {
                    violations.add(at + ": timer '" + duration + "' is not a positive ISO-8601 duration (PT2H) or a number of milliseconds");
                }
            }
            if (error) {
                if (!interrupting) {
                    violations.add(at + ": an error boundary is always interrupting (the scope has already failed)");
                }
                if (repeat || compensate) {
                    violations.add(at + ": an error boundary takes neither repeat nor compensate (a scope that failed"
                            + " has already rolled itself back)");
                }
                var codes = handler.get("error") instanceof List<?> l ? l : List.of(handler.get("error"));
                for (var code : codes) {
                    var c = code == null ? null : String.valueOf(code).trim();
                    if (c == null || !CODE.matcher(c).matches()) {
                        violations.add(at + ": error code '" + code + "' must be upper case (SIN_DISPONIBILIDAD,"
                                + " HTTP_ERROR, HTTP_409, TIMEOUT, COMPENSATED) or *");
                    }
                }
                continue;
            }
            if (repeat && (interrupting || !present(handler.get("timer")))) {
                violations.add(at + ": repeat needs a non-interrupting timer with a duration (interrupting: false)");
            }
            if (compensate && !interrupting) {
                violations.add(at + ": compensate needs an interrupting boundary (a non-interrupting one leaves the"
                        + " scope running)");
            }
            if (message || event) {
                var msg = handler.get("message") instanceof Map<?, ?> m ? m : null;
                if (message && msg == null) {
                    violations.add(at + ": message is a map with name and correlation");
                    continue;
                }
                if (!event && text(msg.get("name")) == null) {
                    violations.add(at + ": message.name names the message to wait for");
                }
                if (event) {
                    var onEvent = handler.get("onEvent") instanceof Map<?, ?> e ? e : null;
                    if (onEvent == null || text(onEvent.get("destination")) == null || text(onEvent.get("type")) == null) {
                        violations.add(at + ": onEvent names the destination and the type of the event");
                    }
                }
            }
        }
        return violations;
    }

    /** The steps some boundary of these scopes continues at; they need no way in of their own. */
    public static Set<String> targets(Collection<?> boundaries) {
        var targets = new HashSet<String>();
        if (boundaries == null) {
            return targets;
        }
        for (var boundary : boundaries) {
            if (boundary instanceof List<?> list) {
                for (var handler : list) {
                    if (handler instanceof Map<?, ?> map && text(map.get("goTo")) != null) {
                        targets.add(text(map.get("goTo")));
                    }
                }
            }
        }
        return targets;
    }

    private static boolean validDuration(Object value) {
        if (value instanceof Number n) {
            return n.longValue() > 0;
        }
        try {
            return Duration.parse(String.valueOf(value).trim()).toMillis() > 0;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private static boolean present(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof String s) {
            return !s.isBlank();
        }
        if (value instanceof Number n) {
            return n.longValue() != 0;
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        return true;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        var s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private static Boolean bool(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s && !s.isBlank()) {
            return Boolean.parseBoolean(s.trim());
        }
        return null;
    }
}
