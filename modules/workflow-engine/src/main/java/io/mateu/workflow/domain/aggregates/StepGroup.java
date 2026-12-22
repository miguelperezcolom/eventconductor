package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

/**
 * A group of steps that fails, and recovers, as one: the steps that name it in their {@code group}.
 *
 * <p>The group fails when one of its steps fails for good (ERROR after its retries, or a TIMEOUT the
 * step does not route itself), or when {@code timeout} elapses since its first step started. Then the
 * engine cancels what is still running or waiting in the group, compensates — newest first — the
 * group's steps that completed and declare a compensation, and routes the flow to {@code onError}
 * (a failure) or {@code onTimeout} (the group's own timeout; {@code onError} when absent). The
 * failure is handled there: the process does not fail and is not rolled back as a whole.
 *
 * <p>A group with no route for what happened fails the process exactly as its step would have.
 *
 * @param timeout milliseconds from the start of the group's first step; 0 for none. Written as a
 *                number of milliseconds or an ISO-8601 duration ({@code PT10M}), like a step's
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StepGroup(
        String id,
        String name,
        String description,
        @JsonDeserialize(using = TimeoutDeserializer.class)
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        long timeout,
        String onError,
        String onTimeout,
        /** The retry policy of the group's steps that declare none of their own (see {@link RetryPolicy}). */
        RetryPolicy retryPolicy
) {

    /** A group without a retry policy: the shape before it had one. */
    public StepGroup(String id, String name, String description, long timeout, String onError, String onTimeout) {
        this(id, name, description, timeout, onError, onTimeout, null);
    }

    /** Whether the group has a time limit of its own. */
    public boolean hasTimeout() {
        return timeout > 0;
    }

    /**
     * Where the flow goes once the group failed and was compensated: {@code onTimeout} (or
     * {@code onError} when it has none) for the group's own timeout, {@code onError} for anything
     * else; null when the group does not handle it.
     */
    public String routeFor(boolean groupTimedOut) {
        if (groupTimedOut && onTimeout != null && !onTimeout.isBlank()) {
            return onTimeout;
        }
        return onError == null || onError.isBlank() ? null : onError;
    }

    /** The steps this group may route to. */
    public java.util.List<String> routes() {
        var routes = new java.util.ArrayList<String>();
        if (onError != null && !onError.isBlank()) routes.add(onError);
        if (onTimeout != null && !onTimeout.isBlank() && !routes.contains(onTimeout)) routes.add(onTimeout);
        return routes;
    }
}
