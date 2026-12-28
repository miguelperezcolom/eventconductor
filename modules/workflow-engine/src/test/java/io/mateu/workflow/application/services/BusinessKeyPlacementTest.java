package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.ProcessIndexRepository;
import io.mateu.workflow.application.out.ProcessPlacementRepository;
import io.mateu.workflow.application.out.ShardRegistry;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.readmodel.ProcessIndexRow;
import io.mateu.workflow.domain.aggregates.BusinessKeyPolicy;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Where a business key goes: where it was placed, unless that shard is gone and what it had there has surely ended. */
class BusinessKeyPlacementTest {

    private static final LocalDateTime LONG_AGO = EngineClock.now().minusHours(2);

    /** The contract of the store, in memory. */
    private static class Store implements ProcessPlacementRepository {
        final Map<String, Placement> placed = new ConcurrentHashMap<>();

        @Override
        public Optional<String> find(String key) {
            return Optional.ofNullable(placed.get(key)).map(Placement::shardId);
        }

        @Override
        public Optional<Placement> read(String key) {
            return Optional.ofNullable(placed.get(key));
        }

        @Override
        public int forget(String prefix, LocalDateTime moment) {
            var before = placed.size();
            placed.entrySet().removeIf(e -> e.getKey().startsWith(prefix) && e.getValue().lastAskedAt().isBefore(moment));
            return before - placed.size();
        }

        @Override
        public String claim(String key, String candidate) {
            return claim(key, candidate, List.of()).shardId();
        }

        @Override
        public Placement claim(String key, String candidate, Collection<String> active) {
            return placed.compute(key, (k, now) -> now == null ? new Placement(candidate, EngineClock.now())
                    : active.contains(now.shardId()) ? new Placement(now.shardId(), EngineClock.now()) : now);
        }

        @Override
        public boolean replace(String key, Placement seen, String shard) {
            return placed.replace(key, seen, new Placement(shard, EngineClock.now()));
        }
    }

    private final Store store = new Store();
    private final ProcessIndexRepository index = mock(ProcessIndexRepository.class);
    private final ShardRegistry registry = mock(ShardRegistry.class);
    private final WorkflowDefinition definition = mock(WorkflowDefinition.class);
    private BusinessKeyPlacement placement;

    @BeforeEach
    void aFleetOfTwoWhereTheShardOfTheKeyIsNot() {
        var definitions = mock(WorkflowDefinitionRepository.class);
        when(definitions.findById("orders")).thenReturn(Optional.of(definition));
        when(definition.keyPolicy()).thenReturn(BusinessKeyPolicy.ALLOW_AFTER_FINISHED);
        when(registry.activeShards()).thenReturn(List.of("s0", "s1"));
        store.placed.put("k", new ProcessPlacementRepository.Placement("gone", LONG_AGO));
        placement = new BusinessKeyPlacement(IngressRouterTest.placementStore(store), registry, index, definitions, true,
                "s0", Duration.ofMinutes(5));
        placement.retired = List.of("gone");
    }

    private void theIndexKnows(ProcessIndexRow... rows) {
        when(index.findAllByBusinessKey("k")).thenReturn(List.of(rows));
    }

    private static ProcessIndexRow run(String id, String status, LocalDateTime created, String shard) {
        return new ProcessIndexRow(id, "k", "Order", "orders", 1, status, 100, created, created, null, created, shard);
    }

    @Test
    void aReusableKeyLeavesARetiredShardOnceWhatItHadHasEnded() {
        theIndexKnows(run("p", "COMPLETED", LONG_AGO.plusSeconds(1), "gone"));

        assertThat(placement.place("orders", "k", "s1")).isEqualTo("s1");
        assertThat(store.find("k")).contains("s1");
    }

    /** Out of the registry is being drained: it may be running a process the index does not know of yet. */
    @Test
    void aKeyStaysOnAShardThatIsNotDeclaredRetired() {
        theIndexKnows(run("p", "COMPLETED", LONG_AGO.plusSeconds(1), "gone"));
        placement.retired = List.of("another");
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("gone");

        // Active and retired at once, as while a shard comes back: active.
        placement.retired = List.of("s0");
        store.placed.put("k", new ProcessPlacementRepository.Placement("s0", LONG_AGO));
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("s0");
    }

    @Test
    void ofManyStartsAtOnceOneMovesTheKeyAndTheOthersFollow() throws Exception {
        theIndexKnows(run("p", "COMPLETED", LONG_AGO.plusSeconds(1), "gone"));
        var starts = 16;
        var together = new CyclicBarrier(starts);
        try (var pool = Executors.newFixedThreadPool(starts)) {
            var answers = pool.invokeAll(IntStream.range(0, starts).<Callable<String>>mapToObj(i -> () -> {
                together.await();
                return placement.place("orders", "k", "s" + i % 2);
            }).toList()).stream().map(answer -> answer.resultNow()).distinct().toList();

            assertThat(answers).hasSize(1);
            assertThat(store.find("k")).contains(answers.getFirst());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "PENDING", "PAUSED", "ERROR", "A_STATUS_OF_A_LATER_VERSION"})
    void aKeyStaysWhileAProcessThatHasItMayGoOn(String status) {
        theIndexKnows(run("old", "COMPLETED", LONG_AGO.minusDays(1), "gone"),
                run("p", status, LONG_AGO.plusSeconds(1), "gone"));
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("gone");
    }

    @Test
    void aKeyThatIsNeverUsedTwiceStays() {
        when(definition.keyPolicy()).thenReturn(BusinessKeyPolicy.UNIQUE);
        theIndexKnows(run("p", "COMPLETED", LONG_AGO.plusSeconds(1), "gone"));
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("gone");
    }

    @Test
    void aKeyThatACompletedProcessKeepsStays() {
        when(definition.keyPolicy()).thenReturn(BusinessKeyPolicy.ALLOW_AFTER_FAILED);
        theIndexKnows(run("p", "COMPLETED", LONG_AGO.plusSeconds(1), "gone"));
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("gone");
    }

    @Test
    void aKeyStaysWhenTheIndexKnowsNothingOfItOrCannotBeRead() {
        theIndexKnows();
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("gone");
        when(index.findAllByBusinessKey("k")).thenThrow(new IllegalStateException("down"));
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("gone");
    }

    /** The start may be on its way to that shard, or created and not indexed yet. */
    @Test
    void aKeyAskedForAfterItsLastRunStaysUntilThatStartIsTooOld() {
        theIndexKnows(run("p", "COMPLETED", LONG_AGO.minusHours(1), "gone"));
        store.placed.put("k", new ProcessPlacementRepository.Placement("gone", EngineClock.now().minusMinutes(1)));
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("gone");

        store.placed.put("k", new ProcessPlacementRepository.Placement("gone", LONG_AGO));
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("s1");
    }

    @Test
    void anActiveShardKeepsItsKeysAndAnEmptyRegistryMovesNone() {
        theIndexKnows(run("p", "COMPLETED", LONG_AGO.plusSeconds(1), "gone"));
        when(registry.activeShards()).thenReturn(List.of());
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("gone");

        store.placed.put("k", new ProcessPlacementRepository.Placement("s0", LONG_AGO));
        when(registry.activeShards()).thenReturn(List.of("s0", "s1"));
        assertThat(placement.place("orders", "k", "s1")).isEqualTo("s0");
    }

    @Test
    void aDoorThatCreatesItselfPlacesNewKeysHereAndIsToldOfTheOthers() {
        store.placed.put("theirs", new ProcessPlacementRepository.Placement("s1", LONG_AGO));
        assertThat(placement.elsewhere("orders", "new")).isNull();
        assertThat(store.find("new")).contains("s0");
        assertThat(placement.elsewhere("orders", "theirs")).isEqualTo("s1");
        assertThat(placement.elsewhere("orders", null)).isNull();
    }

    @Test
    void anEventUsedByOneShardIsKnownToTheOthers() {
        assertThat(placement.wasUsed("receipt")).isFalse();
        placement.used("receipt");
        assertThat(placement.wasUsed("receipt")).isTrue();
        assertThat(store.find("receipt")).isEmpty();
    }

    /** As long as the receipt is kept on the shard that used it, and no longer. */
    @Test
    void anEventIsForgottenByTheFleetWhenItsReceiptIs() {
        placement.used("old");
        placement.used("recent");
        var mark = store.placed.keySet().stream().filter(key -> key.endsWith("old")).findFirst().orElseThrow();
        store.placed.put(mark, new ProcessPlacementRepository.Placement("s1", EngineClock.now().minusDays(8)));
        assertThat(placement.wasUsed("old")).isFalse();

        placement.used("old");      // before it is purged: noted again as of now
        assertThat(placement.wasUsed("old")).isTrue();

        store.placed.put(mark, new ProcessPlacementRepository.Placement("s1", EngineClock.now().minusDays(8)));
        assertThat(placement.forgetUsed()).isEqualTo(1);
        assertThat(placement.wasUsed("recent")).isTrue();
        assertThat(store.find("k")).as("business keys are never forgotten").contains("gone");
    }
}
