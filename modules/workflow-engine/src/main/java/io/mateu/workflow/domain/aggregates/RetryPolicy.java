package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Duration;

/**
 * How a step that failed is tried again: how many more times, and how long it waits before each attempt. Declared
 * on a step ({@code retryPolicy}) or on a step group, as the default of its steps; every field is optional, and
 * what one leaves out comes from the next: the step's policy, then its {@code retries}, then its group's policy,
 * then the engine's {@code workflow.retry.backoff-*} settings.
 *
 * <p>The wait before retry {@code n} (1 for the first) is {@code min(max, backoff × multiplier^(n-1))}, with the
 * engine's jitter.
 *
 * @param retries    attempts after the first; 0 for none
 * @param backoff    the wait before the first retry, an ISO-8601 duration ({@code PT5S})
 * @param multiplier how much longer each wait is than the one before; 1 for a fixed wait
 * @param max        the longest wait, an ISO-8601 duration ({@code PT10M})
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RetryPolicy(Integer retries, String backoff, Double multiplier, String max) {

    /** The most retries a policy may ask for. */
    public static final int MAX_RETRIES = 1000;

    public RetryPolicy {
        backoff = backoff == null || backoff.isBlank() ? null : backoff.trim();
        max = max == null || max.isBlank() ? null : max.trim();
    }

    /** This policy, with what it leaves out taken from {@code fallback} (which may be null). */
    public RetryPolicy over(RetryPolicy fallback) {
        if (fallback == null) {
            return this;
        }
        return new RetryPolicy(retries != null ? retries : fallback.retries,
                backoff != null ? backoff : fallback.backoff,
                multiplier != null ? multiplier : fallback.multiplier,
                max != null ? max : fallback.max);
    }

    /** {@link #backoff} as a duration; null when absent or not a positive ISO-8601 duration. */
    @JsonIgnore
    public Duration backoffDuration() {
        return positive(backoff);
    }

    /** {@link #max} as a duration; null when absent or not a positive ISO-8601 duration. */
    @JsonIgnore
    public Duration maxDuration() {
        return positive(max);
    }

    /** Whether the policy says anything about the waits (as opposed to only how many retries). */
    @JsonIgnore
    public boolean shapesTheWait() {
        return backoff != null || multiplier != null || max != null;
    }

    private static Duration positive(String text) {
        if (text == null) {
            return null;
        }
        try {
            var duration = Duration.parse(text);
            return duration.isNegative() || duration.isZero() ? null : duration;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** What is wrong with the policy, each message starting with {@code where}; empty when it is valid. */
    public java.util.List<String> violations(String where) {
        var problems = new java.util.ArrayList<String>();
        if (retries != null && (retries < 0 || retries > MAX_RETRIES)) {
            problems.add(where + ": retryPolicy.retries must be between 0 and " + MAX_RETRIES);
        }
        if (backoff != null && backoffDuration() == null) {
            problems.add(where + ": retryPolicy.backoff '" + backoff + "' is not a positive ISO-8601 duration (PT5S)");
        }
        if (max != null && maxDuration() == null) {
            problems.add(where + ": retryPolicy.max '" + max + "' is not a positive ISO-8601 duration (PT10M)");
        }
        if (multiplier != null && (multiplier.isNaN() || multiplier < 1.0)) {
            problems.add(where + ": retryPolicy.multiplier must be 1 or more");
        }
        if (backoffDuration() != null && maxDuration() != null && maxDuration().compareTo(backoffDuration()) < 0) {
            problems.add(where + ": retryPolicy.max is shorter than its backoff");
        }
        return problems;
    }
}
