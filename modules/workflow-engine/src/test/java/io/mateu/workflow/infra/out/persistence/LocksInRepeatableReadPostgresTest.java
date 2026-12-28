package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import io.mateu.workflow.application.out.LockService.Grant;
import io.mateu.workflow.application.out.LockService.Outcome;
import io.mateu.workflow.application.services.EventFailures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two processes and one lock on PostgreSQL in REPEATABLE READ, where a transaction does not see what the other did
 * since it began: what it cannot do is done again in a new one, and nobody is left without the lock for good.
 */
class LocksInRepeatableReadPostgresTest {

    private HikariDataSource migrated;
    private HikariDataSource ds;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private JdbcLockService locks;

    @BeforeEach
    void database() {
        PostgresTestDatabase.assumeDocker();
        migrated = PostgresTestDatabase.freshMigratedDatabase();
        ds = new HikariDataSource();
        ds.setJdbcUrl(migrated.getJdbcUrl());
        ds.setUsername(migrated.getUsername());
        ds.setPassword(migrated.getPassword());
        ds.setTransactionIsolation("TRANSACTION_REPEATABLE_READ");
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        locks = new JdbcLockService(jdbc, tx);
        locks.waitTimeoutSeconds = 10;
        locks.leaseMs = 900_000;
        locks.migrateLegacyRowIds();
    }

    @AfterEach
    void close() {
        if (ds != null) {
            ds.close();
            migrated.close();
        }
    }

    /** What the consumer of the event does: a retryable failure starts it over, any other sets it aside. */
    private <T> T asItsEventIsHandled(Supplier<T> first, Supplier<T> again) {
        try {
            return tx.execute(status -> first.get());
        } catch (RuntimeException failure) {
            assertThat(EventFailures.isRetryable(failure)).as(failure.toString()).isTrue();
            return tx.execute(status -> again.get());
        }
    }

    private Outcome elsewhere(String process) {
        return CompletableFuture.supplyAsync(() -> locks.acquire("booking", "B-1", process, "s-" + process)).join();
    }

    @Test
    void aFreeLockTakenSinceTheTransactionBeganIsQueuedFor() {
        var outcome = asItsEventIsHandled(() -> {
            jdbc.queryForObject("SELECT COUNT(*) FROM process_entity", Integer.class);
            assertThat(elsewhere("p1")).isEqualTo(Outcome.ACQUIRED);
            return locks.acquire("booking", "B-1", "p2", "s2");
        }, () -> locks.acquire("booking", "B-1", "p2", "s2"));

        assertThat(outcome).isEqualTo(Outcome.ENQUEUED);
        assertThat(locks.release("booking", "B-1", "p1")).contains(new Grant("booking", "B-1", "p2", "s2"));
    }

    @Test
    void whoeverQueuedSinceTheReleaseBeganGetsTheLock() {
        assertThat(locks.acquire("booking", "B-1", "p1", "s1")).isEqualTo(Outcome.ACQUIRED);

        var granted = asItsEventIsHandled(() -> {
            jdbc.queryForObject("SELECT COUNT(*) FROM process_entity", Integer.class);
            assertThat(elsewhere("p2")).isEqualTo(Outcome.ENQUEUED);
            return locks.release("booking", "B-1", "p1");
        }, () -> locks.release("booking", "B-1", "p1"));

        assertThat(granted).contains(new Grant("booking", "B-1", "p2", "s-p2"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM process_lock_waiter", Integer.class)).isZero();
    }
}
