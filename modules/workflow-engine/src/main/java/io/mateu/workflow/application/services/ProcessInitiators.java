package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.security.Initiator;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Who a process runs for, by process id: what every task the engine dispatches is stamped with (see
 * {@link #stamp}), at the one point tasks leave through, the downstream publishers and the lease of an HTTP or
 * gRPC task, so no call site that builds a task can forget it.
 *
 * <p>Cached: an initiator never changes once its process is created, so a cached one is never stale, and a
 * process that dispatches a hundred steps reads its initiator once. Bounded (LRU), because only processes with
 * work in flight are asked about. A process with none is cached too, as "none".
 */
@Service
public class ProcessInitiators {

    static final int CAPACITY = 10_000;

    private final ProcessRepository processes;
    private final Map<String, Optional<Initiator>> cache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Optional<Initiator>> eldest) {
            return size() > CAPACITY;
        }
    };

    public ProcessInitiators(ProcessRepository processes) {
        this.processes = processes;
    }

    /** The initiator of {@code processId}; null for none, an unknown process or a null id. */
    public Initiator of(String processId) {
        if (processId == null) {
            return null;
        }
        synchronized (cache) {
            var cached = cache.get(processId);
            if (cached != null) {
                return cached.orElse(null);
            }
        }
        Optional<Initiator> found;
        try {
            found = processes.findInitiator(processId);
        } catch (RuntimeException e) {
            EventFailures.rethrowIfTransactionLost(e);
            // Never the reason a task is not dispatched: it goes without, and is not cached.
            return null;
        }
        if (found == null) {
            return null; // not stored yet (the process row is in the same uncommitted transaction): ask again
        }
        synchronized (cache) {
            cache.put(processId, found);
        }
        return found.orElse(null);
    }

    /** {@code event} with its process's initiator, when it is a task that does not carry one yet. */
    public <E> E stamp(E event) {
        if (event instanceof TaskExecutionRequested task && task.initiator() == null && task.processId() != null) {
            var initiator = of(task.processId());
            if (initiator != null) {
                @SuppressWarnings("unchecked") var stamped = (E) task.withInitiator(initiator);
                return stamped;
            }
        }
        return event;
    }
}
