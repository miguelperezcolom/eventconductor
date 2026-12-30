package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.EmbeddedProcessDefinitions;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.cloud.stream.config.BindingServiceProperties;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Says in the log, when the engine starts and when a definition is imported, what a sharded fleet does not do as one
 * might expect: a lock ({@code LOCK} step or {@code processLock}) is kept in its shard's database and excludes nobody
 * on another shard. And, at startup, that its consumer groups are shared with the other shards, and that an option still
 * set has no effect any more. It stops nothing.
 */
@Component
@Slf4j
public class ShardingNotices implements ApplicationRunner {

    private final WorkflowDefinitionRepository definitions;
    private final boolean sharding;
    private final boolean waitingMessageFilter;
    private final ObjectProvider<BindingServiceProperties> bindings;

    /** The groups of KafkaBindingDefaults and of the standalone image: with them, every shard is in the same group. */
    private static final Map<String, String> DEFAULT_GROUPS = Map.of(
            "consumeOutbox-in-0", "orchestrator-outbox", "consumeUpstream-in-0", "orchestrator-upstream");

    public ShardingNotices(WorkflowDefinitionRepository definitions,
                           @Value("${workflow.sharding.enabled:false}") boolean sharding,
                           @Value("${workflow.sharding.message-routing.filter.enabled:false}") boolean waitingMessageFilter,
                           ObjectProvider<BindingServiceProperties> bindings) {
        this.definitions = definitions;
        this.sharding = sharding;
        this.waitingMessageFilter = waitingMessageFilter;
        this.bindings = bindings;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (waitingMessageFilter) {
            log.warn("workflow.sharding.message-routing.filter.enabled has no effect any more: every message is looked"
                    + " up in the database. Remove it from the configuration");
        }
        if (!sharding) {
            return;
        }
        warnOfSharedGroups();
        try {
            var locking = definitions.findAll().stream().filter(definition -> !definition.archived())
                    .filter(ShardingNotices::locks).map(WorkflowDefinition::id).toList();
            if (!locking.isEmpty()) {
                log.warn("Workflow definitions {} use locks (LOCK steps or processLock), and this fleet is sharded: {}",
                        locking, ONE_SHARD_ONLY);
            }
        } catch (RuntimeException e) {
            // The engine boots with its database down: this is only a notice.
            log.warn("Could not look for locks in the stored definitions at startup: {}", e.getMessage());
        }
    }

    /**
     * The topics are one per shard, but Kafka rebalances a group as a whole: with one group for the fleet, a node that
     * stops or starts in one shard pauses the consumers of all of them.
     */
    private void warnOfSharedGroups() {
        var properties = bindings.getIfAvailable();
        if (properties == null) {
            return;
        }
        var shared = DEFAULT_GROUPS.entrySet().stream()
                .filter(each -> properties.getBindings().containsKey(each.getKey())
                        && each.getValue().equals(properties.getGroup(each.getKey())))
                .map(Map.Entry::getValue).sorted().toList();
        if (!shared.isEmpty()) {
            log.warn("This fleet is sharded and this shard uses the default consumer groups {}: every shard that does so"
                    + " stops for a while when a node of any of them stops or starts. Give each shard groups of its own,"
                    + " following the steps of the sharding guide: a new group name on its own reads old messages again",
                    shared);
        }
    }

    /** To be told of every definition that is imported. */
    public void imported(WorkflowDefinition definition) {
        if (sharding && locks(definition)) {
            log.warn("Workflow definition '{}' uses locks (LOCK steps or processLock), and this fleet is sharded: {}",
                    definition.id(), ONE_SHARD_ONLY);
        }
    }

    private static final String ONE_SHARD_ONLY = "a lock excludes only the processes of its own shard. Processes with the"
            + " same lock key on two shards run at the same time";

    static boolean locks(WorkflowDefinition definition) {
        return EmbeddedProcessDefinitions.withEmbedded(List.of(definition)).stream()
                .anyMatch(each -> each.processLock() != null || each.steps() != null
                        && each.steps().stream().anyMatch(step -> StepType.LOCK.equals(step.type())));
    }
}
