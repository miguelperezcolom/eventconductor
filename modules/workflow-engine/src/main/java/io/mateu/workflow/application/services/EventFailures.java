package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.BrokerUnavailableException;
import io.mateu.workflow.application.out.ConcurrentProcessAccessException;
import io.mateu.workflow.application.out.PoisonEventException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.util.concurrent.RejectedExecutionException;

/**
 * Whether a failed event is worth trying again, or is never going to succeed.
 *
 * <p>The engine keeps retrying the first kind forever and parks the second kind at once. That is
 * a deliberate choice over the usual "retry N times, then give up": N attempts is a guess about
 * how long an outage lasts, and getting it wrong drops events that would have worked. If a
 * failure can succeed later, time is the only thing it needs; if it cannot, no number of attempts
 * changes that, and repeating it just buries the log.
 *
 * <p>So the classification carries the weight, and it is deliberately narrow. Only failures
 * <em>known</em> to be about the environment — the database unreachable, a lock not obtained in
 * time, a lost race — count as retryable. Everything else is treated as defective and parked
 * where it can be looked at, which is the safer way to be wrong: a parked event can be replayed
 * once someone understands it, while an event retried forever is an infinite loop nobody reads.
 */
public final class EventFailures {

    /** Cause chains are shallow; a bound is cheaper than tracking visits, and cycles are real. */
    private static final int MAX_CAUSE_DEPTH = 20;

    public static boolean isRetryable(Throwable failure) {
        return isRetryable(failure, true);
    }

    /**
     * The same for what a worker running in this process threw by itself. A database that refuses its writes may be
     * its own, or its own transaction, opened read-only: that is an answer about its work, to be retried as the step
     * says, and not an outage of the engine's.
     */
    public static boolean isRetryableForAWorker(Throwable failure) {
        return isRetryable(failure, false);
    }

    private static boolean isRetryable(Throwable failure, boolean refusedWritesToo) {
        // Poison beats retryable. A defective event — one that names a step, process or definition
        // that does not exist — stays parked even if it also surfaced a retryable-looking failure
        // on the way (a data-access exception raised while loading the row that is not there).
        // Checked first, and across the whole chain, so the incidental exception cannot flip a
        // defective event into one retried forever.
        var depth = 0;
        for (var cause = failure; cause != null && depth++ < MAX_CAUSE_DEPTH; cause = cause.getCause()) {
            if (cause instanceof PoisonEventException || io.mateu.workflow.kafka.PermanentSendFailures.isPermanent(cause)) {
                return false;
            }
        }
        if (DatabaseRefusals.statementTooLarge(failure)) {
            // Reported as a lost connection, and the same statement loses the next one too.
            return false;
        }
        if (refusedWritesToo && DatabaseRefusals.writesRefused(failure) != null) {
            return true;
        }
        depth = 0;
        for (var cause = failure; cause != null && depth++ < MAX_CAUSE_DEPTH; cause = cause.getCause()) {
            if (cause instanceof ConcurrentProcessAccessException
                    || cause instanceof TransientDataAccessException
                    || cause instanceof RecoverableDataAccessException
                    // The database being unreachable is the plainest retryable failure there is,
                    // and Spring files both of these outside the transient family.
                    || cause instanceof DataAccessResourceFailureException
                    || cause instanceof CannotCreateTransactionException
                    // A full embedded worker pool. Nothing is wrong with the message: there is
                    // no room for it this instant, and the outbox is the one place that can hold
                    // it until there is. Parking it would dead-letter a queue being busy.
                    || cause instanceof RejectedExecutionException
                    // The broker would not take what the handler publishes: a refused send, a binding
                    // that could not be created while the brokers were away ("Dispatcher has no
                    // subscribers"), a Kafka client error Kafka itself calls retriable. The command is
                    // fine; parking it dead-lettered operators' cancels during a broker outage.
                    || cause instanceof BrokerUnavailableException
                    || cause instanceof org.springframework.messaging.MessageDeliveryException
                    || isKafkaRetriable(cause)
                    || isMongoUnreachable(cause)) {
                return true;
            }
            if (cause instanceof SQLException sql && (isConnectionFailure(sql) || rolledBackByTheDatabase(sql))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a {@link SQLException} says the connection failed rather than the statement.
     *
     * <p>Spring's exception hierarchy does not always reach these. Stopping the database mid-flight
     * produced {@code JpaSystemException: Unable to rollback against JDBC Connection}, which is
     * neither transient nor a resource failure as far as the translator is concerned, so two
     * process creations were dead-lettered during a ninety-second outage — parked as defective
     * when the only thing wrong was that the database had gone away. Failing to roll back because
     * the connection is gone is the single most retryable thing that can happen to this engine.
     *
     * <p>Matched on SQLState rather than on type, because drivers are inconsistent about which
     * {@code SQLException} subclass they throw but consistent about the state: class {@code 08} is
     * "connection exception" in the SQL standard, class {@code 53} is "insufficient resources",
     * and {@code 57P01}-{@code 57P03} are PostgreSQL shutting down, crashing and refusing
     * connections. The subclass checks stay as a second net for drivers that set no state at all.
     */
    private static boolean isConnectionFailure(SQLException sql) {
        if (sql instanceof SQLTransientException
                || sql instanceof SQLRecoverableException
                || sql instanceof SQLNonTransientConnectionException) {
            return true;
        }
        var state = sql.getSQLState();
        if (state == null && "Connection is closed".equals(sql.getMessage())) {
            // HikariCP's stand-in for a connection it has already evicted (ProxyConnection.ClosedConnection) throws
            // exactly this, with no SQLState. Hikari evicts a connection after a fatal error, so the rollback that
            // follows lands on the stand-in, and Hibernate reports "Unable to rollback against JDBC Connection".
            // The pre-2.53 chaos campaign saw events parked this way while the database was killed, on PostgreSQL
            // and on Oracle: a message and a step's status, dead-lettered by an outage.
            return true;
        }
        if (state == null || state.length() < 2) {
            return false;
        }
        return state.startsWith("08")
                || state.startsWith("53")
                || state.equals("57P01") || state.equals("57P02") || state.equals("57P03");
    }

    /**
     * Whether the database rolled the transaction back itself (a deadlock victim, a serialization failure), here or
     * in any exception chained to this one with {@link SQLException#setNextException}.
     *
     * <p>The chained part is what matters. On MariaDB, a JDBC batch went on past a deadlock: InnoDB had rolled the
     * transaction back, the next statement ran in a fresh one and failed on what the rolled-back statements would
     * have changed first. The pre-2.53 chaos campaign hit this with a CONTINUE_AS_NEW: the old run's release of its
     * business key was rolled back, and the new run's insert of that key failed. Spring translated the batch by its
     * last error, "Duplicate entry", into a {@code DataIntegrityViolationException}, and the event was parked as
     * defective. The process then stayed RUNNING for good. The deadlock was in the chain all along.
     *
     * <p>SQLState {@code 40001} (serialization failure; MySQL/MariaDB report deadlocks with it) and {@code 40P01}
     * (PostgreSQL's deadlock), and the MySQL/MariaDB error codes 1213 (deadlock) and 1205 (lock wait timeout) for
     * drivers that set no state. Oracle's ORA-00060 arrives as {@code 61000} with error code 60.
     *
     * <p>And MariaDB's 1020, «Record has changed since last read; try restarting transaction»: in REPEATABLE READ,
     * where {@code innodb_snapshot_isolation} is on (the default since 11.6.2), a transaction that locks a row another
     * one changed after its snapshot is refused with it. It arrives as {@code HY000}, which says nothing.
     */
    static boolean rolledBackByTheDatabase(SQLException sql) {
        var depth = 0;
        for (var e = sql; e != null && depth++ < MAX_CAUSE_DEPTH; e = e.getNextException()) {
            var state = e.getSQLState();
            if ("40001".equals(state) || "40P01".equals(state)
                    || e.getErrorCode() == 1213 || e.getErrorCode() == 1205
                    || (e.getErrorCode() == RECORD_CHANGED && "HY000".equals(state))
                    || ("61000".equals(state) && e.getErrorCode() == 60)) {
                return true;
            }
        }
        return false;
    }

    /**
     * For the places that log a failure and carry on because what they do is secondary (a trace, a lookup, a
     * ledger row): rethrows the failures that are not theirs to absorb, those that lost the caller's transaction.
     *
     * <p>A JPA read flushes the writes pending in its transaction, so a best-effort read can be where the database
     * rolls the caller's work back. Absorbed there, the handler went on in a transaction that no longer held its
     * earlier writes: the first chaos nightly (kafka-mariadb, seed 38812) saw the trace of a continued process
     * take the deadlock, the next statement fail with "Duplicate entry" on the business key whose release had been
     * rolled back, and the event be parked as defective with the process left RUNNING.
     *
     * <p>Outside a transaction there is nothing to lose, and the failure stays the caller's to absorb.
     */
    public static void rethrowIfTransactionLost(RuntimeException failure) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                && isRetryable(failure)) {
            throw failure;
        }
    }

    /**
     * Whether another writer got there first: the process was busy, or the database gave up one of the two. Nothing of
     * the loser is left, and it goes well a moment later.
     */
    public static boolean lostARace(Throwable failure) {
        var depth = 0;
        for (var cause = failure; cause != null && depth++ < MAX_CAUSE_DEPTH; cause = cause.getCause()) {
            if (cause instanceof ConcurrentProcessAccessException
                    || cause instanceof org.springframework.dao.ConcurrencyFailureException
                    || cause instanceof SQLException sql && rolledBackByTheDatabase(sql)) {
                return true;
            }
        }
        return false;
    }

    /** MariaDB's ER_CHECKREAD. */
    private static final int RECORD_CHANGED = 1020;

    private EventFailures() {
    }

    /** The MongoDB driver's own words for a database it cannot reach now (see {@link #isMongoUnreachable}). */
    private static final java.util.Set<String> MONGO_UNREACHABLE = java.util.Set.of(
            "com.mongodb.MongoSocketException",
            "com.mongodb.MongoTimeoutException",
            "com.mongodb.MongoConnectionPoolClearedException",
            "com.mongodb.MongoNotPrimaryException",
            "com.mongodb.MongoNodeIsRecoveringException");

    /**
     * The MongoDB driver's failures for a database it cannot reach now — a socket that broke or would not open, no
     * server within the selection timeout, a cleared pool, a node that is no primary or is recovering — named by class
     * so this stays free of a compile-time dependency on the driver. Spring translates them into
     * {@link DataAccessResourceFailureException} when they come through {@code MongoTemplate}; a store that talks to
     * the driver directly gets them raw, and they used to be parked as defective: the chaos nightly (embedded-mongo,
     * seed 99574) lost a task's dispatch that way while the database was unreachable for a few seconds.
     */
    private static boolean isMongoUnreachable(Throwable cause) {
        for (Class<?> type = cause.getClass(); type != null; type = type.getSuperclass()) {
            if (MONGO_UNREACHABLE.contains(type.getName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Kafka's own retriable errors (a timeout waiting for a node, no leader for a partition, ...), named by
     * class so this stays free of a compile-time dependency on the Kafka client.
     */
    private static boolean isKafkaRetriable(Throwable cause) {
        for (Class<?> type = cause.getClass(); type != null; type = type.getSuperclass()) {
            if ("org.apache.kafka.common.errors.RetriableException".equals(type.getName())) {
                return true;
            }
        }
        return false;
    }
}
