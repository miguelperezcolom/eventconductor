package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.application.out.LockService.Grant;
import io.mateu.workflow.application.out.LockService.Outcome;
import io.mateu.workflow.application.services.EventFailures;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A process queues for a lock after the transaction that lets it go has begun, and before it does. In REPEATABLE READ
 * that transaction does not see it: the lock was freed with somebody in its queue, and nobody was left to wake them.
 */
class LockQueueBehindASnapshotMariaDbTest {

    @ParameterizedTest
    @ValueSource(strings = {"TRANSACTION_READ_COMMITTED", "TRANSACTION_REPEATABLE_READ"})
    void whoeverQueuedMeanwhileGetsTheLock(String isolation) {
        MariaDbTestDatabase.assumeDocker();
        try (var migrated = MariaDbTestDatabase.freshMigratedDatabase(); var ds = new com.zaxxer.hikari.HikariDataSource()) {
            ds.setJdbcUrl(migrated.getJdbcUrl());
            ds.setUsername(migrated.getUsername());
            ds.setPassword(migrated.getPassword());
            ds.setTransactionIsolation(isolation);
            var jdbc = new JdbcTemplate(ds);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            var locks = new JdbcLockService(jdbc, tx);
            locks.waitTimeoutSeconds = 10;
            locks.leaseMs = 900_000;
            assertThat(locks.acquire("booking", "B-1", "p1", "s1")).isEqualTo(Outcome.ACQUIRED);

            Optional<Grant> granted;
            try {
                granted = tx.execute(status -> {
                    jdbc.queryForObject("SELECT COUNT(*) FROM process_entity", Integer.class);
                    assertThat(CompletableFuture.supplyAsync(() -> locks.acquire("booking", "B-1", "p2", "s2")).join())
                            .isEqualTo(Outcome.ENQUEUED);
                    return locks.release("booking", "B-1", "p1");
                });
            } catch (RuntimeException startOver) {
                assertThat(EventFailures.isRetryable(startOver)).as(startOver.toString()).isTrue();
                assertThat(jdbc.queryForList("SELECT holder_process_id FROM process_lock", String.class)).containsExactly("p1");
                granted = tx.execute(status -> locks.release("booking", "B-1", "p1"));
            }

            assertThat(granted).contains(new Grant("booking", "B-1", "p2", "s2"));
            assertThat(jdbc.queryForList("SELECT holder_process_id FROM process_lock", String.class)).containsExactly("p2");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM process_lock_waiter", Integer.class)).isZero();
        }
    }
}
