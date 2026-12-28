package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.ProcessIndexRepository;
import io.mateu.workflow.application.out.ProcessPlacementRepository;
import io.mateu.workflow.application.out.ProcessPlacementRepository.Placement;
import io.mateu.workflow.application.out.ShardRegistry;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.readmodel.ProcessIndexRow;
import io.mateu.workflow.domain.aggregates.BusinessKeyPolicy;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.time.EngineClock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Which shard of the fleet a business key belongs to, for every door a process is started through: the router
 * (events, schedules) places it on a shard in turn, the ones that answer their caller (the API, the console, an
 * update-with-start, a synchronous invocation) on their own.
 *
 * <p>A key stays where it was placed. It moves in one case only: its shard is declared retired
 * ({@code workflow.sharding.retired-shards}) and is not in the registry, the definition's {@code businessKeyPolicy} lets the key be used again, and the process index confirms that all that was
 * started with it has ended. A shard that is only out of the registry is being drained: it still runs what it has,
 * and an index that is late does not know all of it. The move is one conditional write against the placement that was judged, so of several
 * starts at once one moves the key and the others follow it.
 */
@Component
@Slf4j
public class BusinessKeyPlacement {

    /** Ended, and with nothing left to undo: an ERROR may be rolling back, or be retried. */
    private static final List<ProcessStatus> OVER = List.of(ProcessStatus.COMPLETED, ProcessStatus.CANCELLED,
            ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED);

    private static final int ATTEMPTS = 20;

    /** Of the keys, in the placement table, that are not business keys but events used. */
    private static final String RECEIPT_PREFIX = io.mateu.workflow.input.ReservedBusinessKeys.EVENT_RECEIPT_PREFIX;

    /** The shards the operator says are not coming back; one that is active too is active. */
    @Value("${workflow.sharding.retired-shards:}")
    List<String> retired = List.of();

    /** How long an event used is known to the fleet: as long as its receipt on the shard that used it. */
    @Value("${workflow.events.receipts.retention:P7D}")
    Duration receiptRetention = Duration.ofDays(7);

    private final ObjectProvider<ProcessPlacementRepository> placements;
    private final ShardRegistry shardRegistry;
    private final ProcessIndexRepository processIndex;
    private final WorkflowDefinitionRepository definitions;
    private final boolean sharding;
    private final String shardId;
    /** How long a start that was asked for may take to be seen in the index. */
    private final Duration creationGrace;

    public BusinessKeyPlacement(ObjectProvider<ProcessPlacementRepository> placements, ShardRegistry shardRegistry,
                                ProcessIndexRepository processIndex, WorkflowDefinitionRepository definitions,
                                @Value("${workflow.sharding.enabled:false}") boolean sharding,
                                @Value("${workflow.sharding.shard-id:}") String shardId,
                                @Value("${workflow.flow-control.creation-grace:PT5M}") Duration creationGrace) {
        this.placements = placements;
        this.shardRegistry = shardRegistry;
        this.processIndex = processIndex;
        this.definitions = definitions;
        this.sharding = sharding;
        this.shardId = shardId == null || shardId.isBlank() ? null : shardId;
        this.creationGrace = creationGrace;
    }

    /** This engine's shard; null when it was given none. */
    public String ownShard() {
        return shardId;
    }

    /** Whether keys are placed at all: sharded, with a placement database. */
    public boolean enabled() {
        return sharding && placements.getIfAvailable() != null;
    }

    /**
     * Places {@code businessKey} on this shard, for a door that creates the process itself; null when it is this
     * shard's (or there is nothing to place: no key, not sharded), and else the shard it is on, where the process has
     * to be started.
     */
    public String elsewhere(String workflowDefinitionId, String businessKey) {
        if (!enabled() || shardId == null || businessKey == null || businessKey.isBlank()) {
            return null;
        }
        var shard = place(workflowDefinitionId, businessKey, shardId);
        return shardId.equals(shard) ? null : shard;
    }

    /**
     * The shard {@code businessKey} is on, placing it on {@code candidate} when it is on none.
     *
     * @throws RuntimeException the placement database cannot say: nothing may be started
     */
    public String place(String workflowDefinitionId, String businessKey, String candidate) {
        var store = placements.getObject();
        var active = shardRegistry.activeShards();
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            var placed = store.claim(businessKey, candidate, active);
            // An empty registry says nothing about who left it.
            if (active.isEmpty() || active.contains(placed.shardId())) {
                return placed.shardId();
            }
            var own = placed.shardId().equals(candidate);
            var why = own ? null : whyItStays(workflowDefinitionId, businessKey, placed);
            var stays = own || why != null;
            var shard = stays ? placed.shardId() : active.contains(candidate) ? candidate : active.getFirst();
            // Also when it stays: noted as asked for, so that whoever judges it next knows of this start. Refused
            // when somebody else changed it since it was read: looked at again.
            if (placed.lastAskedAt() != null && !store.replace(businessKey, placed, shard)) {
                continue;
            }
            if (why != null) {
                log.warn("Business key '{}' belongs to shard '{}', which is not in the registry, and stays there: {}."
                        + " Its start goes to that shard: if it is down, nothing is created until it is back",
                        businessKey, shard, why);
            } else if (!own) {
                log.info("Business key '{}' moved from shard '{}', which is retired, to '{}': all that was"
                        + " started with it has ended", businessKey, placed.shardId(), shard);
            }
            return shard;
        }
        throw new IllegalStateException("The shard of business key '" + businessKey + "' keeps changing; try again");
    }

    /** Why the key cannot leave the shard it is placed on, or null when it can. */
    private String whyItStays(String workflowDefinitionId, String businessKey, Placement placed) {
        if (!retired.contains(placed.shardId())) {
            return "the shard is not declared retired (workflow.sharding.retired-shards), so it may still run it";
        }
        var definition = definitions == null ? null : definitions.findById(workflowDefinitionId).orElse(null);
        if (definition == null) {
            return "its workflow '" + workflowDefinitionId + "' is not known here";
        }
        if (definition.keyPolicy() == BusinessKeyPolicy.UNIQUE) {
            return "its workflow never uses a key twice (businessKeyPolicy unique)";
        }
        if (placed.lastAskedAt() == null) {
            return "the placement store does not say when it was last asked for";
        }
        List<ProcessIndexRow> runs;
        try {
            runs = processIndex.findAllByBusinessKey(businessKey);
        } catch (RuntimeException e) {
            return "the process index cannot be read (" + e.getMessage() + ")";
        }
        var last = runs.stream().filter(run -> run.created() != null)
                .max(Comparator.comparing(ProcessIndexRow::created)).orElse(null);
        if (last == null || !placed.shardId().equals(last.shardId())) {
            return "the process index does not know what was last started with it there";
        }
        for (var run : runs) {
            if (!workflowDefinitionId.equals(run.workflowDefinitionId())) {
                return "a process of workflow '" + run.workflowDefinitionId() + "' has it";
            }
            var status = statusOf(run);
            if (status == null || !OVER.contains(status)) {
                return "process " + run.processId() + " has not ended (" + run.status() + ")";
            }
        }
        if (definition.keyPolicy().decide(statusOf(last)) == BusinessKeyPolicy.Decision.KEEP) {
            return "process " + last.processId() + " ended " + last.status() + ", which keeps it";
        }
        // The last start asked for is the last run, or it is old enough not to be on its way any more.
        if (last.created().isBefore(placed.lastAskedAt())
                && !EngineClock.elapsed(placed.lastAskedAt(), creationGrace, EngineClock.now())) {
            return "it was asked for at " + placed.lastAskedAt() + " and what came of it is not in the process index yet";
        }
        return null;
    }

    /** What the index knows of the process that has the key now — the last one; null when nothing, or it cannot say. */
    public ProcessIndexRow known(String businessKey) {
        try {
            return processIndex.findAllByBusinessKey(businessKey).stream().filter(Objects::nonNull)
                    .max(Comparator.comparing(ProcessIndexRow::created, Comparator.nullsFirst(Comparator.naturalOrder())))
                    .orElse(null);
        } catch (RuntimeException e) {
            log.warn("The process index cannot be read for business key '{}': {}", businessKey, e.getMessage());
            return null;
        }
    }

    /**
     * Whether an event was used by a receiver on any shard ({@link #used}): receipts are each shard's own, and a
     * delivery repeated through another shard finds none there.
     */
    public boolean wasUsed(String receiptKey) {
        return enabled() && placements.getObject().read(RECEIPT_PREFIX + receiptKey)
                .filter(mark -> !forgotten(mark)).isPresent();
    }

    /**
     * Tells the fleet that this shard used an event. Not taken back and not essential: when it cannot be written, a
     * delivery repeated through another shard is a new one there, as it was.
     */
    public void used(String receiptKey) {
        if (!enabled()) {
            return;
        }
        try {
            var store = placements.getObject();
            var shard = shardId == null ? "-" : shardId;
            var mark = store.claim(RECEIPT_PREFIX + receiptKey, shard, List.of());
            if (forgotten(mark)) {
                store.replace(RECEIPT_PREFIX + receiptKey, mark, shard);    // not purged yet, and used again now
            }
        } catch (RuntimeException e) {
            log.warn("The other shards could not be told that an event was used: if it is delivered again through one of"
                    + " them, it starts a process again ({})", e.getMessage());
        }
    }

    private boolean forgotten(Placement mark) {
        return mark.lastAskedAt() != null && EngineClock.elapsed(mark.lastAskedAt(), receiptRetention, EngineClock.now());
    }

    /** Purges the events used longer ago than the retention of the receipts. */
    public int forgetUsed() {
        return enabled() ? placements.getObject().forget(RECEIPT_PREFIX, EngineClock.now().minus(receiptRetention)) : 0;
    }

    static ProcessStatus statusOf(ProcessIndexRow row) {
        try {
            return row.status() == null ? null : ProcessStatus.valueOf(row.status());
        } catch (IllegalArgumentException e) {
            return null;    // of a later version
        }
    }
}
