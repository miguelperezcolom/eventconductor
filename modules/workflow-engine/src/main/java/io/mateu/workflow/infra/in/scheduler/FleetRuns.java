package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.application.out.ProcessIndexRepository;
import io.mateu.workflow.application.out.ProcessPlacementRepository;
import io.mateu.workflow.application.readmodel.ProcessIndexRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * What the fleet knows of the processes schedules start, for {@code overlap: skip} in a sharded fleet: the process
 * may be on another shard, and this one's database says nothing of it. The process index does.
 */
@Component
@Slf4j
class FleetRuns {

    /** What the fleet says of a process this shard does not have. */
    enum Run {
        UNFINISHED,
        FINISHED,
        /** No other shard is known to have it. */
        NOT_KNOWN,
        /** The index cannot be read. */
        UNREADABLE
    }

    private final ProcessIndexRepository processIndex;
    private final ObjectProvider<ProcessPlacementRepository> placements;
    private final boolean sharding;
    private final String shardId;

    FleetRuns(ProcessIndexRepository processIndex, ObjectProvider<ProcessPlacementRepository> placements,
              @Value("${workflow.sharding.enabled:false}") boolean sharding,
              @Value("${workflow.sharding.shard-id:}") String shardId) {
        this.processIndex = processIndex;
        this.placements = placements;
        this.sharding = sharding;
        this.shardId = shardId;
    }

    boolean sharded() {
        return sharding;
    }

    Run of(String businessKey) {
        if (!sharding) {
            return Run.NOT_KNOWN;
        }
        try {
            // A row of this shard's, for a process this shard does not have, is one left behind.
            return processIndex.findAllByBusinessKey(businessKey).stream()
                    .filter(row -> row.shardId() != null && !row.shardId().equals(shardId))
                    .map(FleetRuns::runOf)
                    .reduce((one, other) -> one == Run.UNFINISHED ? one : other)
                    .orElse(Run.NOT_KNOWN);
        } catch (RuntimeException e) {
            log.warn("The process index cannot be read for '{}': {}", businessKey, e.getMessage());
            return Run.UNREADABLE;
        }
    }

    /** Whether some shard asked for the process: its key is placed before it is created, and long before it is indexed. */
    boolean askedFor(String businessKey) {
        var store = sharding ? placements.getIfAvailable() : null;
        if (store == null) {
            return false;
        }
        try {
            return store.find(businessKey).isPresent();
        } catch (RuntimeException e) {
            log.warn("The placement of '{}' cannot be read: {}", businessKey, e.getMessage());
            return false;   // the start that comes next cannot be placed either, and fails
        }
    }

    private static Run runOf(ProcessIndexRow row) {
        return CronStarts.UNFINISHED.stream().anyMatch(status -> status.name().equals(row.status()))
                ? Run.UNFINISHED : Run.FINISHED;
    }
}
