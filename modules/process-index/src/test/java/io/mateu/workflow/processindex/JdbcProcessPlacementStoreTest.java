package io.mateu.workflow.processindex;

import io.mateu.workflow.schema.ManagedSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The claim is the fleet's idempotency guarantee, so what is tested is the guarantee rather than the
 * SQL: one key is placed once, everybody who asks gets that same answer, and a claim that cannot be
 * made fails loudly instead of inventing a placement.
 */
class JdbcProcessPlacementStoreTest {

    private DataSource dataSource;
    private JdbcProcessPlacementStore store;

    @BeforeEach
    void freshDatabase() {
        dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:placement-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        new ManagedSchema("process-index", "classpath:db/migration/processindex",
                "eventconductor_process_index_history").migrate(dataSource);
        store = new JdbcProcessPlacementStore(dataSource);
    }

    @Test
    void theFirstClaimWinsTheKey() {
        assertThat(store.claim("order-4711", "s0")).isEqualTo("s0");
    }

    @Test
    void everyLaterClaimGetsTheIncumbentShardHoweverItWasRoundRobined() {
        store.claim("order-4711", "s0");

        // A redelivery of the same creation, round-robined to a different candidate. The candidate
        // loses: the key was already placed, and that placement is not negotiable.
        assertThat(store.claim("order-4711", "s1")).isEqualTo("s0");
        assertThat(store.claim("order-4711", "s2")).isEqualTo("s0");
    }

    @Test
    void differentKeysAreSpreadAcrossTheCandidatesTheyWereOffered() {
        assertThat(store.claim("k1", "s0")).isEqualTo("s0");
        assertThat(store.claim("k2", "s1")).isEqualTo("s1");
        assertThat(store.claim("k3", "s0")).isEqualTo("s0");
    }

    @Test
    void concurrentClaimsOfOneKeyAllAgreeOnOneShard() throws Exception {
        var contenders = 16;
        var barrier = new CyclicBarrier(contenders);
        try (var pool = Executors.newFixedThreadPool(contenders)) {
            List<Callable<String>> claims = IntStream.range(0, contenders)
                    .<Callable<String>>mapToObj(i -> () -> {
                        barrier.await();
                        return store.claim("order-4711", "s" + i);
                    })
                    .toList();

            var answers = pool.invokeAll(claims).stream().map(future -> {
                try {
                    return future.get();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).distinct().toList();

            // One answer, and it is one of the candidates that actually asked.
            assertThat(answers).hasSize(1);
            assertThat(answers.getFirst()).startsWith("s");
        }
    }

    @Test
    void aClaimAgainstAnUnreachableDatabaseFailsRatherThanGuessing() {
        var unreachable = new DriverManagerDataSource(
                "jdbc:h2:mem:gone;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        var broken = new JdbcProcessPlacementStore(unreachable);   // no schema: the table is missing

        // Fail closed. A creation is retryable at its source; a duplicated process is not repairable.
        assertThatThrownBy(() -> broken.claim("order-4711", "s0"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("order-4711");
    }

    /** A claim notes when the key was last asked for, and only while the shard it is on is in the registry. */
    @Test
    void aClaimIsNotedOnlyWhileTheShardOfTheKeyIsActive() throws Exception {
        store.claim("order-4711", "s0");
        placedAt("order-4711", "2026-01-01 10:00:00");

        assertThat(store.claim("order-4711", "s1", List.of("s1")).shardId()).isEqualTo("s0");
        assertThat(store.claim("order-4711", "s1", List.of("s1")).lastAskedAt()).isEqualTo("2026-01-01T10:00:00");

        store.claim("order-4711", "s1", List.of("s0", "s1"));
        assertThat(store.claim("order-4711", "s1", List.of("s1")).lastAskedAt()).isAfter("2026-01-01T10:00:00");
    }

    /** Whoever judged an older placement than the one there now has to look again. */
    @Test
    void aPlacementIsReplacedOnceByThoseWhoSawTheSameOne() {
        var seen = store.claim("order-4711", "s0", List.of());

        assertThat(store.replace("order-4711", seen, "s1")).isTrue();
        assertThat(store.replace("order-4711", seen, "s2")).isFalse();
        assertThat(store.find("order-4711")).contains("s1");
    }

    /** Built while its database was down, it still learns which one it is, and uses that one's statements. */
    @Test
    void aStoreBuiltWithItsDatabaseDownAsksAgainWhichOneItIs() throws Exception {
        var statements = new java.util.ArrayList<String>();
        var up = org.mockito.Mockito.mock(java.sql.Connection.class);
        var metadata = org.mockito.Mockito.mock(java.sql.DatabaseMetaData.class);
        org.mockito.Mockito.when(up.getMetaData()).thenReturn(metadata);
        org.mockito.Mockito.when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
        org.mockito.Mockito.when(up.prepareStatement(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> {
            statements.add(call.getArgument(0));
            throw new java.sql.SQLException("enough");
        });
        var source = org.mockito.Mockito.mock(DataSource.class);
        org.mockito.Mockito.when(source.getConnection()).thenThrow(new java.sql.SQLException("down")).thenReturn(up);

        var late = new JdbcProcessPlacementStore(source);
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> late.claim("order-4711", "s0")).isInstanceOf(IllegalStateException.class);
        }

        assertThat(statements).isNotEmpty().allMatch(sql -> sql.contains("ON CONFLICT"));
    }

    /** A move that was not written is not a move; and one of a placement whose moment is not known is not tried. */
    @Test
    void aPlacementThatCannotBeReplacedSaysSo() {
        var broken = new JdbcProcessPlacementStore(new DriverManagerDataSource(
                "jdbc:h2:mem:gone;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", ""));   // no schema
        var seen = new io.mateu.workflow.application.out.ProcessPlacementRepository.Placement("s0", java.time.LocalDateTime.now());
        assertThatThrownBy(() -> broken.replace("order-4711", seen, "s1"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("order-4711");

        store.claim("order-4711", "s0");
        assertThat(store.replace("order-4711",
                new io.mateu.workflow.application.out.ProcessPlacementRepository.Placement("s0", null), "s1")).isFalse();
        assertThat(store.find("order-4711")).contains("s0");
    }

    private void placedAt(String key, String moment) throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("UPDATE process_placement SET claimed_at = TIMESTAMP '" + moment + "' WHERE business_key = '" + key + "'");
        }
    }

    /** Only the keys under the prefix, taken to the letter, and only the old ones. */
    @Test
    void keysAreForgottenByPrefixAndAge() {
        for (var key : List.of("note_:1", "note_:2", "noteX:1", "order-1")) {
            store.claim(key, "s0");
        }
        assertThat(store.forget("note_:", java.time.LocalDateTime.now().minusHours(1))).isZero();
        assertThat(store.forget("note_:", java.time.LocalDateTime.now().plusDays(1))).isEqualTo(2);
        assertThat(store.read("note_:1")).isEmpty();
        assertThat(store.read("noteX:1").orElseThrow().shardId()).isEqualTo("s0");
        assertThat(store.find("order-1")).contains("s0");
    }

    @Test
    void aStoreThatCannotReadOrForgetSaysSo() {
        var broken = new JdbcProcessPlacementStore(new DriverManagerDataSource(
                "jdbc:h2:mem:gone;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", ""));   // no schema
        assertThatThrownBy(() -> broken.read("order-4711")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> broken.forget("note_:", java.time.LocalDateTime.now())).isInstanceOf(IllegalStateException.class);
    }
}
