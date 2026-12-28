package io.mateu.workflow.processindex;

import io.mateu.workflow.application.readmodel.MessageSubscription;
import io.mateu.workflow.application.readmodel.ProcessIndexRow;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.oracle.OracleContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The read stores on Oracle, where they take their portable paths: the same contracts as on
 * PostgreSQL — the staleness guard, one placement per key, an idempotent subscription, the paged
 * listing — on the schema the Oracle migrations build. Skipped without Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
class OracleReadStoresTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 8, 18, 10, 0);

    static OracleContainer oracle;
    static DataSource dataSource;

    @BeforeAll
    static void startOracle() throws Exception {
        oracle = new OracleContainer(DockerImageName.parse("gvenzl/oracle-free:23-slim-faststart"));
        oracle.start();
        dataSource = new DriverManagerDataSource(oracle.getJdbcUrl(), oracle.getUsername(), oracle.getPassword());
        // The shipped Oracle migrations, through ManagedSchema as a deployment applies them (PL/SQL blocks included).
        new io.mateu.workflow.schema.ManagedSchema("process-index", "classpath:db/migration/processindex",
                "eventconductor_process_index_history").migrate(dataSource);
    }

    @AfterAll
    static void stopOracle() {
        if (oracle != null) {
            oracle.stop();
        }
    }

    @BeforeEach
    void emptyTables() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            for (var table : List.of("process_index", "process_index_search_attribute", "process_placement", "message_subscription")) {
                statement.execute("TRUNCATE TABLE " + table);
            }
        }
    }

    private static ProcessIndexRow row(String id, String key, String status, LocalDateTime created,
                                       LocalDateTime updatedAt) {
        return new ProcessIndexRow(id, key, "Order " + key, "orders", 2, status, 50, created, created, null,
                updatedAt, "s1");
    }

    @Test
    void theAtomicUpsertInsertsUpdatesAndRejectsAStaleEvent() {
        var store = new JdbcProcessIndexStore(dataSource);
        store.upsert(row("p1", "order-1", "RUNNING", T0, T0));
        assertThat(store.findByProcessId("p1").orElseThrow()).isEqualTo(row("p1", "order-1", "RUNNING", T0, T0));

        store.upsert(row("p1", "order-1", "COMPLETED", T0, T0.plusMinutes(1)));
        // A redelivery of the older event, arriving late: it updates nothing.
        store.upsert(row("p1", "order-1", "RUNNING", T0, T0));
        assertThat(store.findByProcessId("p1").orElseThrow().status()).isEqualTo("COMPLETED");

        // The same event twice: still one row, same state.
        store.upsert(row("p1", "order-1", "COMPLETED", T0, T0.plusMinutes(1)));
        assertThat(store.countByStatus()).containsExactly(java.util.Map.entry("COMPLETED", 1L));
    }

    /** Processes created at the same moment: every page takes up where the one before left off. */
    @Test
    void pagesOfProcessesWithTheSameTimeShowEachOnce() {
        var store = new JdbcProcessIndexStore(dataSource);
        for (int i = 0; i < 60; i++) {
            store.upsert(row("p" + i, "order-" + i, "RUNNING", T0, T0));
        }
        var ids = new java.util.ArrayList<String>();
        for (int page = 0; page < 6; page++) {
            store.search(null, false, page, 10).orElseThrow().content().forEach(found -> ids.add(found.processId()));
        }
        assertThat(ids).doesNotHaveDuplicates().hasSize(60);
    }

    /** An empty key, which Oracle stores as NULL: the wait is found by it like by any other. */
    @Test
    void aSubscriptionToAnEmptyKeyIsFound() {
        var store = new JdbcMessageSubscriptionStore(dataSource);
        store.subscribe(new MessageSubscription("se-1", "paid", "", "s1", T0));
        store.subscribe(new MessageSubscription("se-1", "paid", "", "s2", T0));
        assertThat(store.shardsWaitingFor("paid", "")).containsExactly("s2");
        assertThat(store.shardsWaitingFor("paid", "K-1")).isEmpty();
    }

    @Test
    void forgetsPurgedProcessesOnOracle() {
        var store = new JdbcProcessIndexStore(dataSource);
        store.upsert(row("p1", "order-1", "COMPLETED", T0, T0));
        store.upsert(row("p2", "order-2", "RUNNING", T0, T0));
        assertThat(store.deleteByProcessIds(java.util.List.of("p1", "gone"))).isEqualTo(1);
        assertThat(store.findByProcessId("p1")).isEmpty();
        assertThat(store.findByProcessId("p2")).isPresent();
    }

    @Test
    void anEventWithoutAStampAlwaysWinsOnTheAtomicPath() {
        var store = new JdbcProcessIndexStore(dataSource);
        store.upsert(row("p1", "order-1", "RUNNING", T0, T0.plusMinutes(5)));
        store.upsert(row("p1", "order-1", "ERROR", T0, null));
        assertThat(store.findByProcessId("p1").orElseThrow().status()).isEqualTo("ERROR");
    }

    @Test
    void searchAttributesAreProjectedAndSearchedOnOracle() {
        var store = new JdbcProcessIndexStore(dataSource);
        var c9 = io.mateu.workflow.search.SearchAttributeValue.of("customerId",
                io.mateu.workflow.search.SearchAttributeType.KEYWORD, "C-9").orElseThrow();
        var amount = io.mateu.workflow.search.SearchAttributeValue.of("amount",
                io.mateu.workflow.search.SearchAttributeType.NUMBER, "150").orElseThrow();
        var placed = io.mateu.workflow.search.SearchAttributeValue.of("placedOn",
                io.mateu.workflow.search.SearchAttributeType.DATE, "2026-10-01T10:00:00").orElseThrow();
        var r1 = row("p1", "order-1", "RUNNING", T0, T0);
        store.upsert(new ProcessIndexRow(r1.processId(), r1.businessKey(), r1.name(), r1.workflowDefinitionId(), 2,
                r1.status(), 50, T0, T0, null, T0, "s1", java.util.List.of(c9, amount, placed)));
        store.upsert(row("p2", "order-2", "RUNNING", T0.plusMinutes(1), T0));
        // The atomic upsert refuses a stale event — and its attributes with it.
        store.upsert(new ProcessIndexRow("p1", "order-1", "x", "orders", 2, "RUNNING", 50, T0, T0, null,
                T0.minusMinutes(1), "s1", java.util.List.of()));
        assertThat(store.searchAttributesOf("p1")).hasSize(3);

        var found = store.search(null, false, java.util.List.of(
                new io.mateu.workflow.search.SearchAttributeFilter("customerId", io.mateu.workflow.search.SearchAttributeFilter.Op.EQ, "C-9"),
                new io.mateu.workflow.search.SearchAttributeFilter("amount", io.mateu.workflow.search.SearchAttributeFilter.Op.GTE, "100"),
                new io.mateu.workflow.search.SearchAttributeFilter("placedOn", io.mateu.workflow.search.SearchAttributeFilter.Op.LTE, "2026-10-01")),
                0, 10).orElseThrow();
        assertThat(found.content()).extracting(ProcessIndexRow::processId).containsExactly("p1");
        assertThat(store.search(null, false, java.util.List.of(
                new io.mateu.workflow.search.SearchAttributeFilter("amount", io.mateu.workflow.search.SearchAttributeFilter.Op.LT, "100")),
                0, 10).orElseThrow().totalElements()).isZero();
        store.deleteByProcessIds(java.util.List.of("p1"));
        assertThat(store.searchAttributesOf("p1")).isEmpty();
    }

    @Test
    void theListingIsPagedAndFilteredOnOracle() {
        var store = new JdbcProcessIndexStore(dataSource);
        for (var i = 0; i < 5; i++) {
            store.upsert(row("p" + i, "order-" + i, i == 3 ? "ERROR" : "RUNNING", T0.plusMinutes(i), T0));
        }
        var page = store.search(null, false, 0, 2).orElseThrow();
        assertThat(page.totalElements()).isEqualTo(5);
        assertThat(page.content()).extracting(ProcessIndexRow::processId).containsExactly("p4", "p3");

        assertThat(store.search("ORDER-2", false, 0, 10).orElseThrow().content())
                .extracting(ProcessIndexRow::processId).containsExactly("p2");
        // Text, not a LIKE pattern: neither wildcard matches the keys that merely have a character there.
        assertThat(store.search("order_2", false, 0, 10).orElseThrow().content()).isEmpty();
        assertThat(store.search("%", false, 0, 10).orElseThrow().content()).isEmpty();
        assertThat(store.search(null, true, 0, 10).orElseThrow().content())
                .extracting(ProcessIndexRow::processId).containsExactly("p3");
        assertThat(store.findByBusinessKey("order-1").orElseThrow().processId()).isEqualTo("p1");
        assertThat(store.findByWorkflowDefinitionIdAndStatusIn("orders", List.of("ERROR")))
                .extracting(ProcessIndexRow::processId).containsExactly("p3");
    }

    @Test
    void theSingleStatementClaimKeepsTheIncumbentPlacement() throws Exception {
        var store = new JdbcProcessPlacementStore(dataSource);
        assertThat(store.claim("order-4711", "s0")).isEqualTo("s0");
        assertThat(store.claim("order-4711", "s1")).isEqualTo("s0");
        assertThat(store.find("order-4711")).contains("s0");
        assertThat(store.find("unknown")).isEmpty();

        // Concurrent claims of one fresh key, each with its own candidate: all agree on one shard.
        var threads = 8;
        var barrier = new CyclicBarrier(threads);
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var claims = IntStream.range(0, threads)
                    .mapToObj(i -> (Callable<String>) () -> {
                        barrier.await();
                        return store.claim("order-race", "s" + i);
                    }).toList();
            var answers = pool.invokeAll(claims).stream().map(f -> {
                try {
                    return f.get();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).distinct().toList();
            assertThat(answers).hasSize(1);
            assertThat(store.find("order-race")).contains(answers.get(0));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theSubscriptionUpsertIsIdempotentAndMovesAChangedKey() {
        var store = new JdbcMessageSubscriptionStore(dataSource);
        store.subscribe(new MessageSubscription("step-1", "paid", "order-1", "s0", T0));
        store.subscribe(new MessageSubscription("step-1", "paid", "order-1", "s0", T0));
        assertThat(store.shardsWaitingFor("paid", "order-1")).containsExactly("s0");

        store.subscribe(new MessageSubscription("step-1", "paid", "order-2", "s0", T0.plusMinutes(1)));
        assertThat(store.shardsWaitingFor("paid", "order-1")).isEmpty();
        assertThat(store.shardsWaitingFor("paid", "order-2")).containsExactly("s0");

        store.unsubscribe("step-1");
        assertThat(store.shardsWaitingFor("paid", "order-2")).isEmpty();
    }

    @Test
    void everyProcessThatHadAKeyIsFound() {
        var index = new JdbcProcessIndexStore(dataSource);
        index.upsert(row("r1", "again", "COMPLETED", T0, T0));
        index.upsert(row("r2", "again", "RUNNING", T0, T0));
        index.upsert(row("r3", "other", "RUNNING", T0, T0));
        assertThat(index.findAllByBusinessKey("again")).extracting(ProcessIndexRow::processId)
                .containsExactlyInAnyOrder("r1", "r2");
        assertThat(index.findAllByBusinessKey("never")).isEmpty();
    }

    /** Of those who saw the same placement one replaces it, and a claim is noted only while the key's shard is active. */
    @Test
    void aPlacementIsReplacedOnceAndNotedOnlyWhileItsShardIsActive() {
        var store = new JdbcProcessPlacementStore(dataSource);
        var first = store.claim("moves", "s0", List.of("s0"));
        assertThat(store.claim("moves", "s1", List.of("s1"))).isEqualTo(first);
        store.claim("moves", "s1", List.of("s0", "s1"));
        assertThat(store.replace("moves", first, "s1")).isFalse();

        var seen = store.claim("moves", "s1", List.of("s1"));
        assertThat(seen.shardId()).isEqualTo("s0");
        assertThat(store.replace("moves", seen, "s1")).isTrue();
        assertThat(store.replace("moves", seen, "s2")).isFalse();
        assertThat(store.find("moves")).contains("s1");
    }

    /** Only the keys under the prefix, taken to the letter, and only the old ones. */
    @Test
    void keysAreForgottenByPrefixAndAge() {
        var store = new JdbcProcessPlacementStore(dataSource);
        for (var key : List.of("note_:1", "note_:2", "noteX:1", "order-1")) {
            store.claim(key, "s0");
        }
        assertThat(store.forget("note_:", LocalDateTime.now().minusHours(1))).isZero();
        assertThat(store.forget("note_:", LocalDateTime.now().plusDays(1))).isEqualTo(2);
        assertThat(store.read("note_:1")).isEmpty();
        assertThat(store.read("noteX:1").orElseThrow().shardId()).isEqualTo("s0");
        assertThat(store.find("order-1")).contains("s0");
    }
}
