package io.mateu.workflow.integration.polling;

import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Poll state in this process only: lost on restart (every trigger starts again with {@code initial}). */
public final class InMemoryPollStateRepository implements PollStateRepository {

    private final Map<String, PollState> states = new ConcurrentHashMap<>();
    private final Map<String, Instant> seen = new ConcurrentHashMap<>();

    private static String key(String workflowId, String triggerId) {
        return workflowId + "/" + triggerId;
    }

    @Override
    public Optional<PollState> find(String workflowId, String triggerId) {
        return Optional.ofNullable(states.get(key(workflowId, triggerId)));
    }

    @Override
    public Optional<PollState> findByRun(String runId) {
        return states.values().stream()
                .filter(s -> runId.equals(s.runId()) || runId.equals(s.lastRunId()))
                .findFirst();
    }

    @Override
    public List<PollState> findAll() {
        return states.values().stream().sorted(Comparator.comparing(PollState::key)).toList();
    }

    @Override
    public void createIfAbsent(String workflowId, String triggerId, Instant nextRunAt) {
        states.putIfAbsent(key(workflowId, triggerId), PollState.fresh(workflowId, triggerId, nextRunAt));
    }

    @Override
    public synchronized boolean claim(String workflowId, String triggerId, String runId, Instant now, Instant leaseUntil) {
        var state = states.get(key(workflowId, triggerId));
        if (state == null || state.runId() != null || state.nextRunAt().isAfter(now)) {
            return false;
        }
        states.put(state.key(), new PollState(workflowId, triggerId, state.cursor(), state.initialized(), state.nextRunAt(),
                state.lastRunAt(), state.lastOutcome(), state.lastError(), state.lastFound(), state.lastStarted(),
                state.consecutiveFailures(), runId, leaseUntil, state.lastRunId(), state.refused()));
        return true;
    }

    @Override
    public synchronized boolean finish(String runId, PollState outcome) {
        var state = states.get(outcome.key());
        if (state == null || !runId.equals(state.runId())) {
            return false;
        }
        states.put(outcome.key(), new PollState(outcome.workflowId(), outcome.triggerId(), outcome.cursor(),
                outcome.initialized(), outcome.nextRunAt(), outcome.lastRunAt(), outcome.lastOutcome(), outcome.lastError(),
                outcome.lastFound(), outcome.lastStarted(), outcome.consecutiveFailures(), null, null, runId, outcome.refused()));
        return true;
    }

    @Override
    public synchronized void readAgainFrom(String runId, String cursor) {
        findByRun(runId).filter(state -> runId.equals(state.runId()))
                .ifPresent(state -> states.put(state.key(), state.readAgainFrom(cursor)));
    }

    @Override
    public synchronized void recordError(String runId, String error) {
        findByRun(runId).ifPresent(state -> states.put(state.key(), new PollState(state.workflowId(), state.triggerId(),
                state.cursor(), state.initialized(), state.nextRunAt(), state.lastRunAt(), state.lastOutcome(), error,
                state.lastFound(), state.lastStarted(), state.consecutiveFailures(), state.runId(), state.leaseUntil(),
                state.lastRunId(), state.refused())));
    }

    @Override
    public synchronized boolean dueNow(String workflowId, String triggerId, Instant now) {
        var state = states.get(key(workflowId, triggerId));
        if (state == null) {
            return false;
        }
        states.put(state.key(), new PollState(workflowId, triggerId, state.cursor(), state.initialized(), now,
                state.lastRunAt(), state.lastOutcome(), state.lastError(), state.lastFound(), state.lastStarted(),
                state.consecutiveFailures(), state.runId(), state.leaseUntil(), state.lastRunId(), state.refused()));
        return true;
    }

    @Override
    public Set<String> seen(String workflowId, String triggerId, Collection<String> itemKeys) {
        var found = new HashSet<String>();
        for (var itemKey : itemKeys) {
            if (seen.containsKey(key(workflowId, triggerId) + "#" + itemKey)) {
                found.add(itemKey);
            }
        }
        return found;
    }

    @Override
    public void markSeen(String workflowId, String triggerId, Collection<String> itemKeys, Instant now) {
        itemKeys.forEach(itemKey -> seen.put(key(workflowId, triggerId) + "#" + itemKey, now));
    }

    @Override
    public int purgeSeenBefore(Instant cutoff) {
        var before = seen.size();
        seen.values().removeIf(at -> at.isBefore(cutoff));
        return before - seen.size();
    }
}
