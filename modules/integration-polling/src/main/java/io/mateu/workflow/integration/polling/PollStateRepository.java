package io.mateu.workflow.integration.polling;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Where polling triggers keep their state and the items they have seen: the engine's database
 * ({@link JdbcPollStateRepository}, every node sees the same rows) or memory (one node).
 *
 * <p>The run of a poll is claimed with a conditional write ({@link #claim}), so on a cluster exactly one node
 * runs a given poll; its outcome is written only by the holder of that run ({@link #finish}), so a late or
 * redelivered reply of a run that was given up on changes nothing.
 */
public interface PollStateRepository {

    Optional<PollState> find(String workflowId, String triggerId);

    /** The state of the run {@code runId} (in flight, or the last one finished). */
    Optional<PollState> findByRun(String runId);

    List<PollState> findAll();

    /** Creates the state of a trigger never seen, due at {@code nextRunAt}; does nothing when it exists. */
    void createIfAbsent(String workflowId, String triggerId, Instant nextRunAt);

    /**
     * Claims the next run: succeeds only when the trigger is due ({@code next_run_at <= now}) and no run is in
     * flight — atomically, so two nodes cannot both claim it.
     */
    boolean claim(String workflowId, String triggerId, String runId, Instant now, Instant leaseUntil);

    /**
     * Writes how run {@code runId} ended, only if it is still the run in flight; clears the run and records it
     * as the last one.
     *
     * @return false when the run is not in flight any more (a duplicate or late reply)
     */
    boolean finish(String runId, PollState outcome);

    /**
     * Makes the run in flight {@code runId} poll from {@code cursor} and forgets the refused items, which it reads
     * again; does nothing when the run is not in flight any more. A store that does not keep
     * {@link PollState#refused()} has nothing to do here.
     */
    default void readAgainFrom(String runId, String cursor) {
    }

    /** Records why a run failed, for the run in flight or the one that finished last (kafka sends it apart). */
    void recordError(String runId, String error);

    /** Makes a trigger due now (run-now from the API). */
    boolean dueNow(String workflowId, String triggerId, Instant now);

    /** Which of these item keys the trigger has seen. */
    Set<String> seen(String workflowId, String triggerId, Collection<String> itemKeys);

    /** Records these item keys as seen now (first seen, or seen again). */
    void markSeen(String workflowId, String triggerId, Collection<String> itemKeys, Instant now);

    /** Forgets the items not seen since {@code cutoff}; returns how many. */
    int purgeSeenBefore(Instant cutoff);
}
