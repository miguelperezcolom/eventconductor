package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.ConcurrentProcessAccessException;
import io.mateu.workflow.application.out.UnknownStepExecutionException;
import io.mateu.workflow.application.out.UnknownWorkflowDefinitionException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.assertj.core.api.Assertions.assertThat;

class EventFailuresTest {

    @Test
    void lostRacesAreWorthRetrying() {
        assertThat(EventFailures.isRetryable(
                new ConcurrentProcessAccessException("p-1", new RuntimeException()))).isTrue();
    }

    @Test
    void environmentFailuresAreWorthRetrying() {
        assertThat(EventFailures.isRetryable(new CannotAcquireLockException("busy"))).isTrue();
        assertThat(EventFailures.isRetryable(new QueryTimeoutException("slow"))).isTrue();
        assertThat(EventFailures.isRetryable(new DataAccessResourceFailureException("db down"))).isTrue();
        assertThat(EventFailures.isRetryable(new CannotCreateTransactionException("no connection"))).isTrue();
    }

    @Test
    void theMongoDriversOwnUnreachableFailuresAreWorthRetrying() {
        var server = new com.mongodb.ServerAddress("db", 27017);
        assertThat(EventFailures.isRetryable(new com.mongodb.MongoSocketReadException("Prematurely reached end of stream", server))).isTrue();
        assertThat(EventFailures.isRetryable(new com.mongodb.MongoSocketOpenException("Exception opening socket", server))).isTrue();
        assertThat(EventFailures.isRetryable(new com.mongodb.MongoTimeoutException("no server within 10000 ms"))).isTrue();
        // Wrapped, as a store that let it through a use case delivers it.
        assertThat(EventFailures.isRetryable(new IllegalStateException("dispatch failed",
                new com.mongodb.MongoSocketReadException("Exception receiving message", server)))).isTrue();
    }

    @Test
    void aMongoWriteTheDatabaseRefusedIsNot() {
        var error = new com.mongodb.WriteError(121, "Document failed validation", new org.bson.BsonDocument());
        assertThat(EventFailures.isRetryable(new com.mongodb.MongoWriteException(error,
                new com.mongodb.ServerAddress("db", 27017), java.util.Set.of()))).isFalse();
    }

    private static RuntimeException refused(String message, String state, int code) {
        return new org.springframework.orm.jpa.JpaSystemException(new RuntimeException("could not execute statement",
                new java.sql.SQLException(message, state, code)));
    }

    @Test
    void aDatabaseThatTakesNoWritesForNowIsWorthRetrying() {
        for (var readOnly : java.util.List.of(
                refused("ERROR: cannot execute INSERT in a read-only transaction", "25006", 0),
                refused("ORA-16000: database or pluggable database open for read-only access", "72000", 16000),
                refused("The MariaDB server is running with the --read-only option so it cannot execute this statement", "HY000", 1290),
                refused("Server is running in read-only mode", "HY000", 1836))) {
            assertThat(EventFailures.isRetryable(readOnly)).as(readOnly.toString()).isTrue();
            assertThat(DatabaseRefusals.writesRefused(readOnly)).isEqualTo(DatabaseRefusals.Reason.READ_ONLY);
        }
        for (var full : java.util.List.of(
                refused("ERROR: could not extend file: No space left on device", "53100", 0),
                refused("ORA-01536: space quota exceeded for tablespace 'USERS'", "72000", 1536),
                refused("ORA-01653: unable to extend table EC.PROCESS_ENTITY by 128 in tablespace USERS", "72000", 1653),
                refused("The table 'process_entity' is full", "HY000", 1114),
                refused("Got error 28 \"No space left on device\" from storage engine InnoDB", "HY000", 1030))) {
            assertThat(EventFailures.isRetryable(full)).as(full.toString()).isTrue();
            assertThat(DatabaseRefusals.writesRefused(full)).isEqualTo(DatabaseRefusals.Reason.NO_SPACE);
        }
    }

    @Test
    void whatTheDatabaseRefusesForWhatItIsStaysDefective() {
        // The code of --read-only is also that of any other option in the way.
        assertThat(EventFailures.isRetryable(refused(
                "The MariaDB server is running with the --secure-file-priv option so it cannot execute this statement", "HY000", 1290))).isFalse();
        // Another vendor's number is not this one's: ORA-01114 is an I/O error, not MariaDB's full table.
        assertThat(DatabaseRefusals.writesRefused(refused("ORA-01114: IO error writing block to file", "72000", 1114))).isNull();
        assertThat(EventFailures.isRetryable(refused("ORA-01400: cannot insert NULL", "23000", 1400))).isFalse();
    }

    /** The driver closes the connection over it and says so; tried again, it closed the next one, for ever. */
    @Test
    void aStatementTooLargeForTheServerIsNotALostConnection() {
        var packet = new java.sql.SQLNonTransientConnectionException(
                "Packet too big for current server max_allowed_packet value", "08000");
        assertThat(EventFailures.isRetryable(new DataAccessResourceFailureException("could not execute", packet))).isFalse();
        var overridden = new org.springframework.transaction.TransactionSystemException("Could not roll back",
                new java.sql.SQLException("Connection is closed"));
        overridden.initApplicationException(new RuntimeException(packet));
        assertThat(EventFailures.isRetryable(overridden)).isFalse();
    }

    @Test
    void aDefectiveEventIsNot() {
        // A report for a step execution that no longer exists will fail the same way forever.
        assertThat(EventFailures.isRetryable(new java.util.NoSuchElementException("No value present")))
                .isFalse();
        assertThat(EventFailures.isRetryable(new IllegalArgumentException("bad payload"))).isFalse();
        assertThat(EventFailures.isRetryable(new NullPointerException())).isFalse();
    }

    @Test
    void aPoisonEventIsNeverRetried() {
        // Named references that do not resolve fail the same way forever, so they are parked, not
        // retried — now by an explicit type rather than by the incidental NoSuchElementException.
        assertThat(EventFailures.isRetryable(new UnknownStepExecutionException("no-such-step"))).isFalse();
        assertThat(EventFailures.isRetryable(new UnknownWorkflowDefinitionException("no-such-wd"))).isFalse();
    }

    @Test
    void poisonBeatsRetryableEvenWhenWrapped() {
        // The point of the explicit type: a defective event that also surfaced a retryable-looking
        // failure on the way (a lock exception raised while loading the row that is not there) must
        // still be parked, not retried forever. Both orderings of the chain classify as poison.
        assertThat(EventFailures.isRetryable(new UnknownStepExecutionException("no-such-step") {{
            initCause(new CannotAcquireLockException("busy"));
        }})).isFalse();
        assertThat(EventFailures.isRetryable(
                new CannotAcquireLockException("busy", new UnknownStepExecutionException("no-such-step"))))
                .isFalse();
    }

    @Test
    void looksThroughTheCauseChain() {
        // Handlers wrap; the classification must not depend on what is on top.
        assertThat(EventFailures.isRetryable(
                new IllegalStateException("while handling", new CannotAcquireLockException("busy"))))
                .isTrue();
    }

    @Test
    void aRollbackThatFailedBecauseTheDatabaseWentAwayIsWorthRetrying() {
        // The exact shape observed when PostgreSQL was stopped mid-transaction: Spring reports a
        // JpaSystemException that its translator files as neither transient nor a resource
        // failure, and two process creations were dead-lettered for it. SQLState class 08 is
        // "connection exception" — the database was simply gone.
        var connectionGone = new java.sql.SQLException("This connection has been closed.", "08003");

        assertThat(EventFailures.isRetryable(new org.springframework.orm.jpa.JpaSystemException(
                new RuntimeException("Unable to rollback against JDBC Connection", connectionGone))))
                .isTrue();
    }

    @Test
    void recognisesConnectionFailuresByStateAndByType() {
        assertThat(EventFailures.isRetryable(
                new java.sql.SQLException("terminating connection due to administrator command", "57P01")))
                .isTrue();
        assertThat(EventFailures.isRetryable(
                new java.sql.SQLException("out of memory", "53200"))).isTrue();
        // Drivers that set no state at all still say it in the type.
        assertThat(EventFailures.isRetryable(
                new java.sql.SQLRecoverableException("socket closed"))).isTrue();
        assertThat(EventFailures.isRetryable(
                new java.sql.SQLNonTransientConnectionException("connection refused"))).isTrue();
    }

    @Test
    void aStatementLevelSqlErrorIsStillDefective() {
        // Class 23 is integrity constraint violation: retrying it forever is a poison pill, and
        // widening the connection check must not swallow it.
        assertThat(EventFailures.isRetryable(
                new java.sql.SQLException("duplicate key value violates unique constraint", "23505")))
                .isFalse();
        assertThat(EventFailures.isRetryable(
                new java.sql.SQLException("syntax error", "42601"))).isFalse();
        assertThat(EventFailures.isRetryable(new java.sql.SQLException("no state at all"))).isFalse();
    }

    @Test
    void survivesACycleInTheCauseChain() {
        // Java forbids a throwable causing itself, but nothing stops two from causing each other.
        var a = new RuntimeException("a");
        var b = new RuntimeException("b", a);
        a.initCause(b);

        assertThat(EventFailures.isRetryable(a)).isFalse();
    }

    @Test
    void aBatchThatWentOnPastADeadlockIsRetriedNotParked() {
        // MariaDB: the deadlock rolled the transaction back, the batch went on, and its last statement failed on a
        // unique key the rolled-back ones would have released. Translated by that last error, it looks defective.
        var duplicate = new java.sql.BatchUpdateException("Duplicate entry 'k' for key 'process_entity_business_key_key'",
                "23000", 1062, new int[0]);
        duplicate.setNextException(new java.sql.SQLTransactionRollbackException(
                "Deadlock found when trying to get lock; try restarting transaction", "40001", 1213));
        var translated = new org.springframework.dao.DataIntegrityViolationException("could not execute batch",
                new RuntimeException("constraint", duplicate));
        assertThat(EventFailures.isRetryable(translated)).isTrue();
    }

    @Test
    void aDeadlockIsRetriedOnEveryDatabase() {
        assertThat(EventFailures.isRetryable(new java.sql.SQLException("deadlock detected", "40P01"))).isTrue();
        assertThat(EventFailures.isRetryable(new java.sql.SQLException("Lock wait timeout exceeded", "HY000", 1205))).isTrue();
        assertThat(EventFailures.isRetryable(new java.sql.SQLException("ORA-00060: deadlock detected", "61000", 60))).isTrue();
    }

    @Test
    void aPlainDuplicateKeyIsStillParked() {
        var duplicate = new java.sql.BatchUpdateException("Duplicate entry", "23000", 1062, new int[0]);
        assertThat(EventFailures.isRetryable(new org.springframework.dao.DataIntegrityViolationException("dup", duplicate)))
                .isFalse();
    }

    @Test
    void aRollbackOnAConnectionThePoolAlreadyEvictedIsRetried() {
        // What a killed database produced: Hikari's closed-connection stand-in throws "Connection is closed" with no
        // SQLState, under Hibernate's "Unable to rollback against JDBC Connection", under Spring's JpaSystemException.
        var closed = new java.sql.SQLException("Connection is closed");
        var failure = new org.springframework.orm.jpa.JpaSystemException(
                new RuntimeException("Unable to rollback against JDBC Connection", closed));
        assertThat(EventFailures.isRetryable(failure)).isTrue();
        // Only that exact stand-in: another stateless SQLException is not taken for an outage.
        assertThat(EventFailures.isRetryable(new java.sql.SQLException("Column 'x' not found"))).isFalse();
    }

    @Test
    void aBrokerThatWouldNotTakeAnEventIsRetriedNotParked() {
        // Found by the chaos campaign's soak: a cancel published TaskCancellationRequested downstream while
        // the brokers were away, the binding could not be created, and the command was dead-lettered.
        var noBinding = new org.springframework.messaging.MessageDeliveryException(
                "Dispatcher has no subscribers for channel 'application.downstream'.");
        assertThat(EventFailures.isRetryable(new RuntimeException("handler failed", noBinding))).isTrue();
        assertThat(EventFailures.isRetryable(
                new io.mateu.workflow.application.out.BrokerUnavailableException("refused"))).isTrue();
        assertThat(EventFailures.isRetryable(new RuntimeException(
                new org.apache.kafka.common.errors.TimeoutException("Timed out waiting for a node assignment")))).isTrue();
    }

    @Test
    void aBrokerFailureDoesNotUnparkADefectiveEvent() {
        var poison = new UnknownStepExecutionException("se-1");
        poison.initCause(new io.mateu.workflow.application.out.BrokerUnavailableException("refused"));
        assertThat(EventFailures.isRetryable(poison)).isFalse();
    }

    @Test
    void aMessageThatCannotBeConvertedIsStillParked() {
        assertThat(EventFailures.isRetryable(
                new org.springframework.messaging.converter.MessageConversionException("unreadable payload"))).isFalse();
    }

    /** MariaDB in REPEATABLE READ from 11.6.2 on, as Spring and Hibernate hand it over: no class of theirs says it. */
    @Test
    void aRowChangedSinceTheTransactionBeganIsALostRace() {
        var changed = new java.sql.SQLException(
                "(conn=42) Record has changed since last read in table 'process_entity'; try restarting transaction", "HY000", 1020);
        for (var thrown : java.util.List.<RuntimeException>of(
                new org.springframework.jdbc.UncategorizedSQLException("ConnectionCallback", "SELECT 1", changed),
                new org.springframework.orm.jpa.JpaSystemException(new RuntimeException("could not execute statement", changed)))) {
            assertThat(EventFailures.isRetryable(thrown)).as(thrown.toString()).isTrue();
            assertThat(EventFailures.lostARace(thrown)).as(thrown.toString()).isTrue();
        }
        // Another vendor's number is not this one's.
        assertThat(EventFailures.isRetryable(new RuntimeException(new java.sql.SQLException("ORA-01020", "72000", 1020)))).isFalse();
        assertThat(EventFailures.lostARace(new DataAccessResourceFailureException("db down"))).isFalse();
    }
}
