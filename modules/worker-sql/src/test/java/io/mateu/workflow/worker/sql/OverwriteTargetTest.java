package io.mateu.workflow.worker.sql;

import io.mateu.workflow.worker.api.ReplyNotAcceptedException;
import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Who waits for whom, and how a wait ends. That each database keeps two real jobs apart is told by the end-to-end
 * suite, on each of them; here, what each one is asked.
 */
class OverwriteTargetTest {

    private static final Duration LONG = Duration.ofMinutes(1);

    private final OverwriteTarget target = new OverwriteTarget();
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;

    @BeforeEach
    void database() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        jdbc.execute("create table price (id int)");
        jdbc.update("insert into price values (1)");
    }

    /** Runs {@code second} while another job holds the table, which it lets go once {@code release} is done. */
    private void whileAnotherOverwrites(Runnable second, CountDownLatch release) throws Exception {
        var holds = new CountDownLatch(1);
        var first = CompletableFuture.runAsync(() -> transaction.executeWithoutResult(tx -> {
            target.empty(jdbc, "price", null, LONG);
            holds.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            jdbc.update("insert into price values (2)");
        }));
        assertThat(holds.await(30, TimeUnit.SECONDS)).isTrue();
        try {
            second.run();
        } finally {
            release.countDown();
            first.get(30, TimeUnit.SECONDS);
        }
    }

    private void overwrite(TaskContext context, Duration limit) {
        transaction.executeWithoutResult(tx -> {
            target.empty(jdbc, "PRICE", context, limit);
            jdbc.update("insert into price values (3)");
        });
    }

    @Test
    void theSecondWaitsForTheFirstAndLeavesOneCopy() throws Exception {
        var release = new CountDownLatch(1);
        var context = mock(TaskContext.class);
        when(context.isCancelled()).thenAnswer(asked -> { // asked only while it waits
            release.countDown();
            return false;
        });

        whileAnotherOverwrites(() -> overwrite(context, LONG), release);

        verify(context, atLeastOnce()).isCancelled();
        assertThat(jdbc.queryForList("select id from price", Integer.class)).containsExactly(3);
    }

    @Test
    void aCancelledTaskAndOneThatWaitedTooLongWriteNothing() throws Exception {
        var cancelled = mock(TaskContext.class);
        when(cancelled.isCancelled()).thenReturn(true);

        whileAnotherOverwrites(() -> {
            assertThatThrownBy(() -> overwrite(cancelled, LONG)).isInstanceOfSatisfying(TaskFailure.class, f -> {
                assertThat(f.code()).isEqualTo("CANCELLED");
                assertThat(f.retryable()).isFalse();
            });
            assertThatThrownBy(() -> overwrite(null, Duration.ZERO)).isInstanceOfSatisfying(TaskFailure.class, f -> {
                assertThat(f.code()).isEqualTo("OVERWRITE_TIMEOUT");
                assertThat(f.retryable()).isTrue();
            });
        }, new CountDownLatch(1));

        assertThat(jdbc.queryForList("select id from price", Integer.class)).containsExactly(2);
    }

    /** Neither is the step's failure: the task is delivered again. */
    @Test
    void aWorkerThatStopsGivesTheTaskBack() throws Exception {
        whileAnotherOverwrites(() -> {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> overwrite(null, LONG)).isInstanceOf(ReplyNotAcceptedException.class);
            assertThat(Thread.interrupted()).as("told again once the transaction is over").isTrue();
            target.stop();
            assertThatThrownBy(() -> overwrite(null, LONG)).isInstanceOf(ReplyNotAcceptedException.class);
            target.start();
        }, new CountDownLatch(1));

        assertThat(jdbc.queryForList("select id from price", Integer.class)).containsExactly(2);
    }

    /** A connection of a database that says yes to whatever it is asked. */
    private static Connection of(String product, int version, int isolation) throws SQLException {
        var connection = mock(Connection.class, RETURNS_DEEP_STUBS);
        when(connection.getMetaData().getDatabaseProductName()).thenReturn(product);
        when(connection.getMetaData().getDatabaseMajorVersion()).thenReturn(version);
        when(connection.getMetaData().getURL()).thenReturn("jdbc:" + product);
        when(connection.getTransactionIsolation()).thenReturn(isolation);
        when(connection.getAutoCommit()).thenReturn(true);
        var yes = mock(ResultSet.class, RETURNS_DEEP_STUBS);
        when(yes.next()).thenReturn(true, false, true, false);
        when(yes.getInt(1)).thenReturn(1);
        when(yes.getMetaData().getColumnCount()).thenReturn(1);
        var prepared = mock(PreparedStatement.class);
        when(prepared.executeQuery()).thenReturn(yes);
        when(connection.prepareStatement(anyString())).thenReturn(prepared);
        var statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        return connection;
    }

    private void empties(Connection connection) {
        var dataSource = new SingleConnectionDataSource(connection, true);
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(tx ->
                target.empty(new JdbcTemplate(dataSource), "price", null, LONG));
    }

    private static String prepared(Connection connection) throws SQLException {
        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        return String.join("\n", sql.getAllValues());
    }

    @Test
    void eachDatabaseIsAskedInItsOwnWay() throws Exception {
        var postgres = of("PostgreSQL", 17, Connection.TRANSACTION_READ_COMMITTED);
        empties(postgres);
        assertThat(prepared(postgres)).contains("pg_try_advisory_xact_lock");

        var sqlServer = of("Microsoft SQL Server", 16, Connection.TRANSACTION_READ_COMMITTED);
        empties(sqlServer);
        assertThat(prepared(sqlServer)).contains("sp_getapplock");

        for (var product : new String[]{"MariaDB", "MySQL"}) {
            var connection = of(product, 11, Connection.TRANSACTION_READ_COMMITTED);
            empties(connection);
            assertThat(prepared(connection)).contains("get_lock").as("once the transaction is over").contains("release_lock");
        }

        var another = of("Another", 1, Connection.TRANSACTION_READ_COMMITTED);
        empties(another);
        verify(another.createStatement(), atLeastOnce()).executeUpdate("delete from price");
    }

    /** A table somebody else has is asked for again; any other refusal is the job's. */
    @Test
    void theTableItselfIsLockedWhereNothingLessWillDo() throws Exception {
        var repeatable = of("PostgreSQL", 17, Connection.TRANSACTION_REPEATABLE_READ);
        when(repeatable.createStatement().execute(contains("nowait"))).thenThrow(new SQLException("busy", "55P03")).thenReturn(false);
        empties(repeatable);
        verify(repeatable).rollback(any());

        var oracle = of("Oracle", 23, Connection.TRANSACTION_READ_COMMITTED);
        when(oracle.createStatement().execute(contains("wait 1"))).thenThrow(new SQLException("not yours", "42000", 942));
        assertThatThrownBy(() -> empties(oracle)).hasRootCauseMessage("not yours");
    }
}
