package io.mateu.workflowdist;

import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.application.services.IngressRouter;
import io.mateu.workflow.application.services.MessageDispatcher;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.domain.services.InboundEvents;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.ShardedFleet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * DIST-44: a business key names one process in the whole fleet, whichever door and whichever shard its starts
 * come through — the API as well as the router, with the registry empty, with the shard that had it retired or being drained, and
 * for one event delivered to two shards.
 */
class Dist44ShardedStartsTest {

    static ShardedFleet fleet;
    static ConfigurableApplicationContext a;
    static ConfigurableApplicationContext b;
    static Path registry;

    @BeforeAll
    static void up() throws Exception {
        fleet = new ShardedFleet("starts", true);
        registry = Files.createTempFile("shard-registry", ".txt");
        active(fleet.shards);
        var settings = Map.of("workflow.sharding.registry-file", registry.toString(),
                "workflow.sharding.registry-refresh-ms", "200",
                "workflow.sharding.retired-shards", "gone",
                "workflow.flow-control.creation-grace", "PT8S");
        a = fleet.start(0, "a", settings);
        b = fleet.start(1, "b", settings);
    }

    @AfterAll
    static void down() {
        fleet.close();
    }

    @BeforeEach
    void bothActive() throws Exception {
        active(fleet.shards);
        Thread.sleep(1_000);
    }

    static void active(String... shards) throws Exception {
        var tmp = registry.resolveSibling(registry.getFileName() + ".tmp");
        Files.writeString(tmp, String.join(",", shards));
        Files.move(tmp, registry, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static String key() {
        return "k-" + UUID.randomUUID();
    }

    static void route(ConfigurableApplicationContext pod, String definition, String key) {
        pod.getBean(IngressRouter.class).route(new ProcessCreationRequested(definition, key, List.of(), null,
                AuthorizationContext.SYSTEM));
    }

    static long total(String key) {
        return fleet.processes(key).stream().mapToLong(Long::longValue).sum();
    }

    static void settle(String key) throws Exception {
        await().atMost(Duration.ofSeconds(90)).until(() -> total(key) >= 1);
        Thread.sleep(3_000);
    }

    /** The API of one shard starts it; the retry reaches the other one, which starts nothing and does not say it did. */
    @Test
    void anApiStartRetriedOnTheOtherShardIsOneProcess() throws Exception {
        var key = key();
        assertThat(a.getBean(ProcessOperationsService.class).start("sharded-simple", key, List.of(), null, null).created()).isTrue();
        var second = b.getBean(ProcessOperationsService.class).start("sharded-simple", key, List.of(), null, null);
        settle(key);
        assertThat(fleet.processes(key)).containsExactly(1L, 0L);
        assertThat(second.created()).isFalse();
        assertThat(second.process()).isNull();
    }

    /** The API's start places the key, so a start through the router goes to the shard that has the process. */
    @Test
    void anApiStartAndAnEventWithItsKeyAreOneProcess() throws Exception {
        for (int i = 0; i < 2; i++) {     // round-robin: one of the two would have gone to the other shard
            var key = key();
            a.getBean(ProcessOperationsService.class).start("sharded-simple", key, List.of(), null, null);
            route(b, "sharded-simple", key);
            settle(key);
            assertThat(fleet.processes(key)).containsExactly(1L, 0L);
        }
    }

    /** A placement already made is honoured whatever the registry says, an empty one included. */
    @Test
    void aKeyAlreadyPlacedStaysWhereItIsWhileTheRegistryIsEmpty() throws Exception {
        var key = key();
        route(a, "sharded-simple", key);
        settle(key);
        var owner = fleet.processes(key).get(0) == 1 ? 0 : 1;
        active();
        Thread.sleep(1_500);
        route(owner == 0 ? b : a, "sharded-simple", key);
        Thread.sleep(5_000);
        assertThat(total(key)).as("processes per shard %s", fleet.processes(key)).isEqualTo(1);
    }

    /**
     * The key's last run finished on a shard that is declared retired, and its policy lets it be used again: the
     * starts that ask for it at once, from both shards, all go to one shard that is there.
     */
    @Test
    void aReusableKeyOfAShardThatIsGoneMovesToOneThatIsThere() throws Exception {
        DistInfra.createTopics(List.of("upstream-gone"));
        for (int round = 0; round < 5; round++) {
            var key = key();
            fleet.fleet.update("insert into process_placement(business_key, shard_id, claimed_at) values (?, 'gone', ?)",
                    key, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusHours(2)));
            fleet.fleet.update("insert into process_index(process_id, business_key, workflow_definition_id, status,"
                            + " created, finished, updated_at, shard_id) values (?, ?, 'sharded-reuse', 'COMPLETED', ?, ?, ?, 'gone')",
                    UUID.randomUUID().toString(), key,
                    java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(119)),
                    java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(118)),
                    java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(118)));
            try (var pool = Executors.newFixedThreadPool(8)) {
                var all = new ArrayList<Future<?>>();
                for (int i = 0; i < 8; i++) {
                    var pod = i % 2 == 0 ? a : b;
                    all.add(pool.submit(() -> route(pod, "sharded-reuse", key)));
                }
                for (var one : all) {
                    one.get();
                }
            }
            settle(key);
            assertThat(fleet.processes(key)).as("one shard has them all").containsOnlyOnce(0L);
        }
    }

    /** One event is one process, also when its redelivery reaches another shard and the key could be used again. */
    @Test
    void anEventDeliveredAgainThroughTheOtherShardStartsNothing() throws Exception {
        var order = UUID.randomUUID().toString();
        var event = new InboundEvent("sharded-orders", "evt-" + order, "/shop", "sharded.order", null, null, null,
                "application/json", "{\"orderId\":\"" + order + "\"}", null);
        var key = "sharded-" + order;
        a.getBean(InboundEventService.class).receive(event);
        await().atMost(Duration.ofSeconds(90)).until(() -> total(key) == 1 && Objects.equals("COMPLETED",
                Optional.ofNullable(fleet.status(0, key)).orElse(fleet.status(1, key))));
        assertThat(a.getBean(InboundEventService.class).receive(event).duplicates()).hasSize(1);
        var elsewhere = b.getBean(InboundEventService.class).receive(event);
        Thread.sleep(4_000);
        assertThat(total(key)).as("processes per shard %s", fleet.processes(key)).isEqualTo(1);
        assertThat(elsewhere.duplicates()).hasSize(1);
    }

    /**
     * A shard that is only out of the registry is being drained and still runs what it has. The index may not know of
     * its last process, so the key stays there however long ago it was asked for, through either door.
     */
    @Test
    void aKeyStaysOnAShardThatIsBeingDrainedWhenTheIndexIsLate() throws Exception {
        for (var throughTheRouter : List.of(false, true)) {
            var key = key();
            active(fleet.shards);
            Thread.sleep(1_000);
            var owner = b.getBean(ProcessOperationsService.class);
            owner.start("sharded-reuse-wait", key, List.of(), null, null);
            await().atMost(Duration.ofSeconds(60)).until(() -> fleet.waiting(1, key));
            a.getBean(MessageDispatcher.class).dispatch(new MessageReceived("sharded-go", key, List.of()));
            await().atMost(Duration.ofSeconds(60)).until(() -> fleet.fleet.queryForList(
                    "select status from process_index where business_key = ?", String.class, key).contains("COMPLETED"));
            fleet.stopProjector();
            try {
                assertThat(owner.start("sharded-reuse-wait", key, List.of(), null, null).created()).isTrue();
                await().atMost(Duration.ofSeconds(60)).until(() -> fleet.waiting(1, key));
                active(fleet.shards[0]);
                Thread.sleep(9_000);     // past the creation grace

                if (throughTheRouter) {
                    route(a, "sharded-reuse-wait", key);
                } else {
                    a.getBean(ProcessOperationsService.class).start("sharded-reuse-wait", key, List.of(), null, null);
                }
                Thread.sleep(8_000);
                assertThat(fleet.processes(key).get(0)).as("started on the other shard").isZero();
            } finally {
                fleet.startProjector();
            }
        }
    }

    /** Past the retention of the receipts an event delivered again is a new one, also for what the fleet keeps. */
    @Test
    void anEventDeliveredAgainAfterTheRetentionIsANewOne() {
        var order = UUID.randomUUID().toString();
        var event = event(order);
        var key = "sharded-" + order;
        a.getBean(InboundEventService.class).receive(event);
        await().atMost(Duration.ofSeconds(90)).until(() -> total(key) == 1 && Objects.equals("COMPLETED",
                Optional.ofNullable(fleet.status(0, key)).orElse(fleet.status(1, key))));
        var eightDaysAgo = java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusDays(8));
        assertThat(fleet.db(0).update("delete from inbound_event_receipt where event_id = ?", event.id())).isEqualTo(1);
        assertThat(fleet.fleet.update("update process_placement set claimed_at = ? where business_key = ?", eightDaysAgo,
                mark(event))).isEqualTo(1);

        assertThat(b.getBean(InboundEventService.class).receive(event).duplicates()).isEmpty();
        await().atMost(Duration.ofSeconds(60)).until(() -> total(key) == 2);
        // Used again now: noted again for the fleet.
        assertThat(a.getBean(InboundEventService.class).receive(event).duplicates()).hasSize(1);
    }

    /** The keys the fleet keeps its own notes under are nobody's to start a process with. */
    @Test
    void aProcessCannotTakeAKeyTheFleetKeepsForItself() {
        var order = UUID.randomUUID().toString();
        var event = event(order);
        assertThatThrownBy(() -> a.getBean(ProcessOperationsService.class).start("sharded-simple", mark(event), List.of(), null, null))
                .isInstanceOf(io.mateu.workflow.input.InputLimits.InputRejectedException.class);
        assertThat(b.getBean(InboundEventService.class).receive(event).duplicates()).isEmpty();
        await().atMost(Duration.ofSeconds(60)).until(() -> total("sharded-" + order) == 1);
    }

    private static InboundEvent event(String order) {
        return new InboundEvent("sharded-orders", "evt-" + order, "/shop", "sharded.order", null, null, null,
                "application/json", "{\"orderId\":\"" + order + "\"}", null);
    }

    private static String mark(InboundEvent event) {
        return "ec:event-receipt:" + InboundEvents.receiptKey("trigger:sharded-trigger/on-order", event);
    }
}
