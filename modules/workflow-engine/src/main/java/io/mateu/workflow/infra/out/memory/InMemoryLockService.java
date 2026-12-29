package io.mateu.workflow.infra.out.memory;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.LockService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * In-heap {@link LockService} for {@code memory} mode. A single JVM owns every process here, so a
 * global monitor is all the mutual exclusion the queue needs — there is no second writer to race,
 * which is the whole reason memory mode exists. The JDBC implementation is what earns its keep
 * across pods.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "memory", matchIfMissing = true)
public class InMemoryLockService implements LockService {

    /**
     * A NUL can never appear in a {@code lockName} (a definition-declared identifier), so it is a
     * safe separator: no two distinct {@code (name, key)} pairs collide on the composite id, the
     * way a space would let {@code ("a b", "c")} and {@code ("a", "b c")} both become {@code "a b c"}.
     */
    private static final char SEP = '\u0000';

    @Value("${workflow.lock.lease-ms:900000}")
    long leaseMs;

    private record Holder(String processId, String stepExecutionId, LocalDateTime leaseDeadline) {}

    private record Waiter(String processId, String stepExecutionId) {}

    private final Map<String, Holder> held = new HashMap<>();
    private final Map<String, Deque<Waiter>> queues = new HashMap<>();

    private static String id(String lockName, String lockKey) {
        return lockName + SEP + lockKey;
    }

    private LocalDateTime newLease() {
        return EngineClock.after(java.time.Duration.ofMillis(leaseMs));
    }

    @Override
    public synchronized Outcome acquire(String lockName, String lockKey, String processId, String stepExecutionId) {
        String id = id(lockName, lockKey);
        Holder current = held.get(id);
        if (current == null) {
            held.put(id, new Holder(processId, stepExecutionId, newLease()));
            return Outcome.ACQUIRED;
        }
        if (current.processId().equals(processId)) {
            return Outcome.ACQUIRED; // reentrant
        }
        Deque<Waiter> queue = queues.computeIfAbsent(id, k -> new ArrayDeque<>());
        boolean alreadyWaiting = queue.stream().anyMatch(w -> w.processId().equals(processId));
        if (!alreadyWaiting) {
            queue.addLast(new Waiter(processId, stepExecutionId));
        }
        return Outcome.ENQUEUED;
    }

    @Override
    public synchronized List<Outcome> acquireAll(List<Request> requests, String processId) {
        return acquireEach(requests, processId);
    }

    @Override
    public synchronized Outcome tryAcquire(String lockName, String lockKey, String processId) {
        String id = id(lockName, lockKey);
        Holder current = held.get(id);
        if (current == null) {
            held.put(id, new Holder(processId, null, newLease()));
            return Outcome.ACQUIRED;
        }
        return current.processId().equals(processId) ? Outcome.ACQUIRED : Outcome.BUSY;
    }

    @Override
    public synchronized Optional<Grant> release(String lockName, String lockKey, String processId) {
        String id = id(lockName, lockKey);
        Holder current = held.get(id);
        if (current == null || !current.processId().equals(processId)) {
            return Optional.empty();
        }
        return reassignOrFree(id, lockName, lockKey);
    }

    /**
     * Whether any of these processes holds a lock or waits in a lock's queue — what the retention
     * purge asks before deleting a process (a terminal one never should; if it does, it is kept).
     */
    public synchronized boolean holdsOrAwaitsAny(java.util.Collection<String> processIds) {
        return held.values().stream().anyMatch(h -> processIds.contains(h.processId()))
                || queues.values().stream().flatMap(Deque::stream).anyMatch(w -> processIds.contains(w.processId()));
    }

    @Override
    public synchronized void pin(String processId) {
        held.replaceAll((id, holder) -> holder.processId().equals(processId)
                ? new Holder(holder.processId(), holder.stepExecutionId(), null) : holder);
    }

    @Override
    public synchronized void unpin(String processId) {
        held.replaceAll((id, holder) -> holder.processId().equals(processId) && holder.leaseDeadline() == null
                ? new Holder(holder.processId(), holder.stepExecutionId(), newLease()) : holder);
    }

    @Override
    public synchronized List<Grant> releaseAll(String processId) {
        List<Grant> grants = new ArrayList<>();
        List<String> heldByMe = held.entrySet().stream()
                .filter(e -> e.getValue().processId().equals(processId))
                .map(Map.Entry::getKey)
                .toList();
        for (String id : heldByMe) {
            reassignOrFree(id, nameOf(id), keyOf(id)).ifPresent(grants::add);
        }
        leaveQueues(processId);
        return grants;
    }

    @Override
    public synchronized List<Held> heldBy(String processId) {
        return held.entrySet().stream().filter(e -> e.getValue().processId().equals(processId))
                .map(e -> new Held(nameOf(e.getKey()), keyOf(e.getKey()))).toList();
    }

    @Override
    public synchronized void leaveQueues(String processId) {
        queues.values().forEach(queue -> queue.removeIf(w -> w.processId().equals(processId)));
        queues.entrySet().removeIf(e -> e.getValue().isEmpty());
    }

    @Override
    public void expireLeases(LocalDateTime now, java.util.function.Predicate<String> stillNeedsIt,
                             java.util.function.Consumer<Grant> wake) {
        // Outside the monitor: both look at a process, and waking one takes that process's own lock.
        for (var entry : expired(now).entrySet()) {
            boolean needed = stillNeedsIt.test(entry.getValue().processId());
            expire(entry.getKey(), entry.getValue(), needed).ifPresent(wake);
        }
    }

    private synchronized Map<String, Holder> expired(LocalDateTime now) {
        var expired = new HashMap<String, Holder>();
        held.forEach((id, holder) -> {
            if (holder.leaseDeadline() != null && holder.leaseDeadline().isBefore(now)) {
                expired.put(id, holder);
            }
        });
        return expired;
    }

    /** Renews or passes on one expired lock, unless it changed since it was looked at. */
    private synchronized Optional<Grant> expire(String id, Holder seen, boolean needed) {
        if (held.get(id) != seen) {
            return Optional.empty();
        }
        if (needed) {
            held.put(id, new Holder(seen.processId(), seen.stepExecutionId(), newLease()));
            return Optional.empty();
        }
        return reassignOrFree(id, nameOf(id), keyOf(id));
    }

    /** Hand the lock to the earliest waiter (a {@link Grant}) or free it if none wait. */
    private Optional<Grant> reassignOrFree(String id, String lockName, String lockKey) {
        Deque<Waiter> queue = queues.get(id);
        if (queue != null && !queue.isEmpty()) {
            Waiter next = queue.pollFirst();
            if (queue.isEmpty()) {
                queues.remove(id);
            }
            held.put(id, new Holder(next.processId(), next.stepExecutionId(), newLease()));
            return Optional.of(new Grant(lockName, lockKey, next.processId(), next.stepExecutionId()));
        }
        held.remove(id);
        return Optional.empty();
    }

    private static String nameOf(String id) {
        return id.substring(0, id.indexOf(SEP));
    }

    private static String keyOf(String id) {
        return id.substring(id.indexOf(SEP) + 1);
    }
}
