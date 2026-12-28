package io.mateu.workflowdist;

import io.mateu.workflow.application.services.CommandDispatcher;
import io.mateu.workflow.application.services.MessageDispatcher;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.dtos.events.domain.ProcessCancellationRequested;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.ShardedFleet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * DIST-45: what reaches a process of a shard with two pods from another shard — a broadcast message, whichever pod
 * consumes it, with {@code workflow.sharding.message-routing.filter.enabled} still set; the retry of a failed step;
 * and a command given before the fleet's index knows the process, which is refused instead of being lost.
 */
class Dist45ShardedCommandsAndMessagesTest {

    static ShardedFleet fleet;

    @BeforeAll
    static void up() {
        fleet = new ShardedFleet("cmds", true);
        var settings = Map.of("workflow.sharding.message-routing.filter.enabled", "true");
        fleet.start(0, "a", settings);
        fleet.start(1, "b", settings);
        fleet.start(1, "b2", settings);
    }

    @AfterAll
    static void down() {
        fleet.close();
    }

    static String key() {
        return "c-" + UUID.randomUUID();
    }

    static void create(int shard, String definition, String key) {
        DistInfra.publishToAsync("upstream-" + fleet.shards[shard], new ProcessCreationRequested(definition, key, List.of()));
        DistInfra.flushProducer();
    }

    static String id(int shard, String key) {
        return fleet.db(shard).queryForObject("select id from process_entity where business_key = ?", String.class, key);
    }

    static void indexed(String id, String status) {
        await().atMost(Duration.ofSeconds(90)).until(() -> fleet.fleet.queryForList(
                "select status from process_index where process_id = ?", String.class, id).contains(status));
    }

    @Test
    void aBroadcastMessageCompletesItsWaitWhicheverPodConsumesIt() {
        for (int round = 0; round < 2; round++) {
            var keys = new ArrayList<String>();
            for (int i = 0; i < 12; i++) {
                keys.add(key());
            }
            keys.forEach(key -> create(1, "sharded-wait", key));
            await().atMost(Duration.ofSeconds(120)).until(() -> keys.stream().allMatch(key -> fleet.waiting(1, key)));
            await().atMost(Duration.ofSeconds(60)).until(() -> fleet.pendingOutbox(1) == 0);
            keys.forEach(key -> fleet.pods.get("a").getBean(MessageDispatcher.class)
                    .dispatch(new MessageReceived("sharded-go", key, List.of())));
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(keys)
                    .allSatisfy(key -> assertThat(fleet.status(1, key)).isEqualTo("COMPLETED")));
        }
    }

    @Test
    void aFailedStepIsRetriedFromTheOtherShard() {
        var key = key();
        create(1, "sharded-fail", key);
        await().atMost(Duration.ofSeconds(90)).until(() -> fleet.count(1, "select count(*) from step_execution_entity s"
                + " join process_entity p on p.id = s.process_id where p.business_key = ? and s.step_id = 'work'"
                + " and s.status in ('RUNNING', 'PENDING')", key) == 1);
        var id = id(1, key);
        var step = fleet.db(1).queryForObject("select id from step_execution_entity where process_id = ? and step_id = 'work'",
                String.class, id);
        DistInfra.publishToAsync("upstream-" + fleet.shards[1], new TaskStatusChanged(step, TaskStatus.ERROR, List.of(), id));
        DistInfra.flushProducer();
        indexed(id, "ERROR");
        fleet.pods.get("a").getBean(ProcessOperationsService.class).retryStep(id, step, null);
        await().atMost(Duration.ofSeconds(60)).until(() -> "RUNNING".equals(fleet.status(1, key)));
    }

    /** Neither here nor in the index yet: said to who asks, not parked where nobody who has the process looks. */
    @Test
    void aCommandForAProcessTheFleetDoesNotKnowYetIsRefused() throws Exception {
        fleet.stopProjector();
        var key = key();
        try {
            create(1, "sharded-wait", key);
            await().atMost(Duration.ofSeconds(90)).until(() -> fleet.waiting(1, key));
            var dispatcher = fleet.pods.get("a").getBean(CommandDispatcher.class);
            assertThatThrownBy(() -> dispatcher.dispatch(new ProcessCancellationRequested(null, id(1, key))))
                    .hasMessageContaining(id(1, key));
            // The shard that has it needs no index.
            fleet.pods.get("b").getBean(CommandDispatcher.class).dispatch(new ProcessCancellationRequested(null, id(1, key)));
            await().atMost(Duration.ofSeconds(60)).until(() -> "CANCELLED".equals(fleet.status(1, key)));
        } finally {
            fleet.startProjector();
        }
    }
}
