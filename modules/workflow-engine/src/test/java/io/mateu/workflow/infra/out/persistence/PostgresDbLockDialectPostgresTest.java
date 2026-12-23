package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PostgresDbLockDialect} against a real PostgreSQL: the contract, plus the relay gate (shared by
 * every relay, exclusive for the chaos tests), which only PostgreSQL's shared advisory locks implement.
 * Skipped without Docker.
 */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-postgres")
class PostgresDbLockDialectPostgresTest extends DbLockDialectContract {

    @Override
    HikariDataSource newMigratedDatabase() {
        return PostgresTestDatabase.freshMigratedDatabase();
    }

    @Override
    DbLockDialect newDialect() {
        return new PostgresDbLockDialect();
    }

    @Override
    void lockTimeout(Statement statement, int seconds) throws java.sql.SQLException {
        statement.execute("SET lock_timeout = '" + seconds + "s'");
    }

    @Test
    void theRelayGateIsSharedByRelaysAndExclusiveAgainstAFreeze() throws Exception {
        try (var relay1 = dataSource.getConnection();
             var relay2 = dataSource.getConnection();
             var chaos = dataSource.getConnection()) {
            // Two relays drain at the same time: the gate never makes them wait on each other.
            assertThat(dialect.tryRelayGate(relay1)).isTrue();
            assertThat(dialect.tryRelayGate(relay2)).isTrue();
            // A test freezing every relay takes the gate's id exclusively — not while one drains.
            assertThat(dialect.tryLock(chaos, DIST_RELAY_GATE_ID)).isFalse();

            dialect.releaseRelayGate(relay1);
            dialect.releaseRelayGate(relay2);
            assertThat(dialect.tryLock(chaos, DIST_RELAY_GATE_ID)).isTrue();
            // Frozen: no relay passes the gate until the freeze lifts.
            assertThat(dialect.tryRelayGate(relay1)).isFalse();

            dialect.unlock(chaos, DIST_RELAY_GATE_ID);
            assertThat(dialect.tryRelayGate(relay1)).isTrue();
            dialect.releaseRelayGate(relay1);
        }
    }

    /** The id workflow-dist-e2e's chaos tests lock exclusively to freeze every relay at once. */
    private static final long DIST_RELAY_GATE_ID = 111222333L;

    @Test
    void noSchedulerLockSharesTheRelayGatesId() {
        // On the gate's id a leader lock would starve whenever any relay drained, and freeze every
        // relay while it was held.
        assertThat(AnalyticsRollupProjector.LOCK_ID).isNotEqualTo(DIST_RELAY_GATE_ID);
    }
}
