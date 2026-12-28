package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.EmbeddedProcessDefinitions;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Says in the log, when the engine starts and when a definition is imported, what a sharded fleet does not do as one
 * might expect: a lock ({@code LOCK} step or {@code processLock}) is kept in its shard's database and excludes nobody
 * on another shard. And, at startup, that an option still set has no effect any more. It stops nothing.
 */
@Component
@Slf4j
public class ShardingNotices implements ApplicationRunner {

    private final WorkflowDefinitionRepository definitions;
    private final boolean sharding;
    private final boolean waitingMessageFilter;

    public ShardingNotices(WorkflowDefinitionRepository definitions,
                           @Value("${workflow.sharding.enabled:false}") boolean sharding,
                           @Value("${workflow.sharding.message-routing.filter.enabled:false}") boolean waitingMessageFilter) {
        this.definitions = definitions;
        this.sharding = sharding;
        this.waitingMessageFilter = waitingMessageFilter;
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
