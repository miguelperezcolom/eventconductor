package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.util.List;

/**
 * A boundary handler on a scope — a PROCESS step, whose child process is the scope: what happens to the
 * group of steps it runs when a timer elapses, a message or an event arrives, or a business error escapes
 * it. BPMN's boundary events, on the step that already owns a group of steps.
 *
 * <p>Exactly one trigger:
 * <ul>
 *   <li>{@code timer} — a duration from the moment the scope started ({@code PT2H}, or milliseconds), or
 *       {@code until} — a moment;</li>
 *   <li>{@code message} — a message sent through the message API, correlated like a WAIT_FOR_MESSAGE
 *       (this is also how a caller interrupts a scope "from outside": it sends the message);</li>
 *   <li>{@code onEvent} — a domain event, correlated like a WAIT_FOR_MESSAGE's {@code onEvent}: the key the
 *       event's {@code correlationKey} renders must equal {@code message.correlation};</li>
 *   <li>{@code error} — the business error codes (a TaskFailure code, {@code HTTP_ERROR}, a named HTTP
 *       error, {@code TIMEOUT}, {@code COMPENSATED}, or {@code *} for any) that end the scope ERROR.</li>
 * </ul>
 *
 * <p>{@code interrupting} (default true): the scope is cut short — its in-flight work cancelled, its child
 * process cancelled, or rolled back when {@code compensate} — and the flow continues at {@code goTo}
 * instead of after the scope. Non-interrupting (timers, messages and events only): {@code goTo} runs beside
 * the scope, which keeps going; with {@code repeat} a timer fires again every {@code timer} while the scope
 * is still running. An error boundary is always interrupting — the scope has already failed — and catches
 * the failure: the process does not fail, it goes on at {@code goTo}.
 *
 * @param id           names the boundary (letters, digits, {@code -}, {@code _}); defaults to
 *                     {@code boundary-<n>}, its 1-based position
 * @param name         a label for the console and the graph
 * @param timer        a duration, from when the scope started
 * @param until        a moment, instead of a duration
 * @param message      a message to wait for
 * @param onEvent      a domain event to wait for
 * @param error        the error codes this boundary catches
 * @param interrupting whether the scope is cut short (default true)
 * @param repeat       non-interrupting timers only: fire again every {@code timer}
 * @param compensate   interrupting timer/message/event boundaries: roll the scope back (its completed
 *                     compensable steps undone, newest first) instead of only cancelling it
 * @param goTo         the step the flow continues at
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"id", "name", "timer", "until", "message", "onEvent", "error", "interrupting", "repeat",
        "compensate", "goTo"})
public record Boundary(
        String id,
        String name,
        @JsonDeserialize(using = TimeoutDeserializer.class)
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        long timer,
        Moment until,
        Message message,
        EventWait onEvent,
        @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
        List<String> error,
        Boolean interrupting,
        Boolean repeat,
        Boolean compensate,
        String goTo) {

    /** What a message boundary waits for: a message name and the expression its correlation key must equal. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Message(String name, String correlation) {
    }

    public enum Kind { TIMER, MESSAGE, EVENT, ERROR }

    /** Its trigger, or null when it declares none or more than one (an import error). */
    @JsonIgnore
    public Kind kind() {
        int count = 0;
        Kind kind = null;
        if (timer > 0 || until != null) {
            count++;
            kind = Kind.TIMER;
        }
        // An event boundary may carry a message too: its correlation (and, optionally, its name).
        if (message != null || onEvent != null) {
            count++;
            kind = onEvent != null ? Kind.EVENT : Kind.MESSAGE;
        }
        if (error != null && !error.isEmpty()) {
            count++;
            kind = Kind.ERROR;
        }
        return count == 1 ? kind : null;
    }

    @JsonIgnore
    public boolean isInterrupting() {
        return kind() == Kind.ERROR || !Boolean.FALSE.equals(interrupting);
    }

    @JsonIgnore
    public boolean repeats() {
        return Boolean.TRUE.equals(repeat);
    }

    @JsonIgnore
    public boolean compensates() {
        return Boolean.TRUE.equals(compensate);
    }

    /** Whether this error boundary catches a failure with this code ({@code *} catches any, a code or none). */
    public boolean catches(String code) {
        if (error == null) {
            return false;
        }
        for (var declared : error) {
            if (declared == null) {
                continue;
            }
            var trimmed = declared.trim();
            if ("*".equals(trimmed) || code != null && trimmed.equals(code)) {
                return true;
            }
        }
        return false;
    }

    /** Its id, or {@code boundary-<n>} for the boundary at this 0-based position. */
    public String effectiveId(int index) {
        return id != null && !id.isBlank() ? id.trim() : "boundary-" + (index + 1);
    }
}
