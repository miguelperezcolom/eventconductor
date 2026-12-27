package io.mateu.workflow.integration.polling;

import java.time.Instant;

/**
 * The state of one polling trigger, kept between its runs and shared by every node.
 *
 * @param cursor              what the last successful poll's {@code cursor} template gave; null before any
 * @param initialized         whether a poll has succeeded once (until then {@code initial: skip} applies)
 * @param nextRunAt           when it is due
 * @param lastRunAt           when its last run finished (well or not)
 * @param lastOutcome         OK or FAILED; null before any run
 * @param lastError           why the last failed run failed (never a secret: the worker's reason)
 * @param lastFound           how many items the last successful poll found
 * @param lastStarted         how many of them it handed to the trigger as new
 * @param consecutiveFailures failed runs since the last successful one
 * @param runId               the run in flight, null when none
 * @param leaseUntil          until when the run in flight is waited for; past it, it counts as failed
 * @param lastRunId           the run that finished last (a late log line of it still finds the row)
 * @param refused             the items its trigger refused and has not been given again; null when none
 */
public record PollState(String workflowId, String triggerId, String cursor, boolean initialized, Instant nextRunAt,
                        Instant lastRunAt, Outcome lastOutcome, String lastError, Integer lastFound, Integer lastStarted,
                        int consecutiveFailures, String runId, Instant leaseUntil, String lastRunId,
                        Refused refused) {

    /** How a run ended. */
    public enum Outcome { OK, FAILED }

    /**
     * Items read by the poll that its trigger could not use.
     *
     * @param cursor the cursor the first of them was read with: from it, the source gives them again
     * @param since  when the first of them was refused
     * @param by     the trigger that refused them ({@code PollTriggers.triggerHash}): changed, it is given them again
     */
    public record Refused(String cursor, Instant since, String by) {
    }

    /** A state with nothing refused. */
    public PollState(String workflowId, String triggerId, String cursor, boolean initialized, Instant nextRunAt,
                     Instant lastRunAt, Outcome lastOutcome, String lastError, Integer lastFound, Integer lastStarted,
                     int consecutiveFailures, String runId, Instant leaseUntil, String lastRunId) {
        this(workflowId, triggerId, cursor, initialized, nextRunAt, lastRunAt, lastOutcome, lastError, lastFound,
                lastStarted, consecutiveFailures, runId, leaseUntil, lastRunId, null);
    }

    /** This state polling from {@code newCursor}, with nothing refused. */
    public PollState readAgainFrom(String newCursor) {
        return new PollState(workflowId, triggerId, newCursor, initialized, nextRunAt, lastRunAt, lastOutcome, lastError,
                lastFound, lastStarted, consecutiveFailures, runId, leaseUntil, lastRunId, null);
    }

    PollState withRefused(Refused newRefused) {
        return new PollState(workflowId, triggerId, cursor, initialized, nextRunAt, lastRunAt, lastOutcome, lastError,
                lastFound, lastStarted, consecutiveFailures, runId, leaseUntil, lastRunId, newRefused);
    }

    /** A trigger never polled: due at {@code now}. */
    public static PollState fresh(String workflowId, String triggerId, Instant now) {
        return new PollState(workflowId, triggerId, null, false, now, null, null, null, null, null, 0, null, null, null);
    }

    /** Whether a run is in flight (whatever its lease says). */
    public boolean inFlight() {
        return runId != null;
    }

    /** The key a pause is kept under, and the one this state is listed by: {@code <workflow>/<trigger>}. */
    public String key() {
        return workflowId + "/" + triggerId;
    }
}
