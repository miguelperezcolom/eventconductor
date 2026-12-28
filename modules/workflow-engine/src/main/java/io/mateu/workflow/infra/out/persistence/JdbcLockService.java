package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.LockService;
import io.mateu.workflow.application.services.EventFailures;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * JDBC {@link LockService} for {@code jpa} mode. It coordinates across pods through the database:
 * the held lock is one row in {@code process_lock} keyed by {@code (lockName, lockKey)}, and both
 * acquire and release open by taking {@code SELECT … FOR UPDATE} on that row, so the two are
 * serialized per key across every pod — the same discipline {@link JdbcProcessLockService} uses for
 * the per-process row lock.
 *
 * <p>The queue lives in {@code process_lock_waiter}, ordered by {@code enqueued_at}. On release the
 * earliest waiter (if any) is promoted to holder in the same transaction, so no window exists where
 * the lock is free but a waiter is still queued behind it.
 *
 * <p>The composite key is materialised into a single {@code id} column ({@link LockRowId}:
 * {@code <name length>:<lockName>:<lockKey>}, printable so PostgreSQL accepts it) so the mutex is a
 * plain primary key and {@code FOR UPDATE} is
 * a by-id lookup. The first acquirer of a fresh key races on that INSERT, which runs under a savepoint;
 * the loser rolls back to it on the duplicate key (PostgreSQL would abort the whole transaction
 * otherwise) and retries the {@code FOR UPDATE} path once, by which point the winner's row is visible
 * and it enqueues.
 *
 * <p>Portable across the supported databases: no {@code ON CONFLICT}, no {@code SKIP LOCKED} and no
 * {@code LIMIT} (the first waiter is one fetched row). Tested on PostgreSQL, MariaDB, Oracle and H2.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
@Slf4j
public class JdbcLockService implements LockService {

    final JdbcTemplate jdbcTemplate;
    final TransactionTemplate transactionTemplate;

    private final RowLockWait rowLockWait = new RowLockWait();

    /** Null until the first release. The isolation is the pool's: the same for every transaction. */
    private volatile Boolean snapshots;

    /** Bounds how long an acquire/release waits for the per-key row lock before giving up. */
    @Value("${workflow.lock.wait-timeout-seconds:10}")
    int waitTimeoutSeconds;

    /** How long a hold lasts before the reaper may evict it (crash backstop). Generous by design. */
    @Value("${workflow.lock.lease-ms:900000}")
    long leaseMs;

    /** The width of {@code lock_key}. */
    @Override
    public int maxKeyLength() {
        return 255;
    }

    private static String rowId(String lockName, String lockKey) {
        return LockRowId.of(lockName, lockKey);
    }

    /** Set once the legacy-id rewrite has run successfully; see {@link #migrateLegacyRowIds()}. */
    private volatile boolean legacyIdsChecked;

    /**
     * Rewrites the ids of rows written by the old NUL-joined encoding, so a lock held across the
     * upgrade is still found (and still excludes) under the new one. Only H2 can hold such rows —
     * PostgreSQL rejected every one of those inserts — and a held lock is short-lived, so this is
     * normally a no-op scan of a near-empty table.
     *
     * <p>Runs lazily, before the first lock operation of this instance, not at startup: a boot must
     * never wait on the database (DIST-08 boots a pod with PostgreSQL paused). Until it succeeds it is
     * retried on the next operation; a failure is logged, never thrown.
     */
    public void migrateLegacyRowIds() {
        if (legacyIdsChecked) {
            return;
        }
        synchronized (this) {
            if (legacyIdsChecked) {
                return;
            }
            try {
                rewriteLegacyRowIds();
                legacyIdsChecked = true;
            } catch (RuntimeException e) {
                log.warn("Could not check process_lock for legacy ids: {}", e.getMessage());
            }
        }
    }

    /** The rewrite itself, unguarded; returns how many rows it rewrote. */
    public int rewriteLegacyRowIds() {
        var rows = jdbcTemplate.query("SELECT id, lock_name, lock_key FROM process_lock",
                (rs, i) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)});
        int rewritten = 0;
        for (String[] row : rows) {
            if (LockRowId.isLegacy(row[0])) {
                rewritten += jdbcTemplate.update("UPDATE process_lock SET id = ? WHERE id = ?",
                        rowId(row[1], row[2]), row[0]);
            }
        }
        if (rewritten > 0) {
            log.info("Rewrote {} process_lock id(s) from the NUL-separated encoding", rewritten);
        }
        return rewritten;
    }

    private Timestamp newLease() {
        return Timestamp.valueOf(EngineClock.after(java.time.Duration.ofMillis(leaseMs)));
    }

    @Override
    public Outcome acquire(String lockName, String lockKey, String processId, String stepExecutionId) {
        migrateLegacyRowIds();
        return acquireRetryingTheFirstInsert(lockName, lockKey, processId, stepExecutionId, true);
    }

    /** In one transaction, the caller's if there is one: it keeps the row of each lock until it ends. */
    @Override
    public java.util.List<Outcome> acquireAll(java.util.List<Request> requests, String processId) {
        return transactionTemplate.execute(status -> acquireEach(requests, processId));
    }

    @Override
    public Outcome tryAcquire(String lockName, String lockKey, String processId) {
        migrateLegacyRowIds();
        return acquireRetryingTheFirstInsert(lockName, lockKey, processId, null, false);
    }

    /**
     * The first acquirers of a fresh key race on its INSERT: the loser's FOR UPDATE locked nothing (the
     * row did not exist yet) and its INSERT hits the winner's key. It retries once, on the FOR UPDATE
     * path — by then the winner's row is visible, FOR UPDATE blocks on it and reads the holder, and the
     * loser enqueues. The retry runs in the same transaction, which is usually the caller's (the step
     * over a process runs in one): the INSERT therefore runs under a savepoint, rolled back to on the
     * duplicate key, because on PostgreSQL a failed statement aborts the whole transaction («current
     * transaction is aborted, commands ignored until end of transaction block», 25P02).
     */
    private Outcome acquireRetryingTheFirstInsert(String lockName, String lockKey, String processId,
                                                  String stepExecutionId, boolean enqueue) {
        return transactionTemplate.execute(status -> {
            var outcome = acquireInTx(lockName, lockKey, processId, stepExecutionId, enqueue);
            if (outcome != null) {
                return outcome;
            }
            log.debug("Lost the first acquire of {}/{} to another process; retrying", lockName, lockKey);
            outcome = acquireInTx(lockName, lockKey, processId, stepExecutionId, enqueue);
            if (outcome == null) {
                // Let go and taken again meanwhile; or, in REPEATABLE READ, there and out of this transaction's sight
                // until it starts over. Nothing is wrong with the event: whoever asked does it again.
                throw new CannotAcquireLockException("Lock row " + rowId(lockName, lockKey) + " inserted by another "
                        + "process twice while acquiring it");
            }
            return outcome;
        });
    }

    /** The outcome, or null when another acquirer inserted the fresh row first (retry). */
    private Outcome acquireInTx(String lockName, String lockKey, String processId,
                                String stepExecutionId, boolean enqueue) {
        String id = rowId(lockName, lockKey);
        String holder = lockRowForUpdate(id);
        if (holder == null) {
            return insertUnderSavepoint(id, lockName, lockKey, processId, stepExecutionId) ? Outcome.ACQUIRED : null;
        }
        if (processId.equals(holder)) {
            return Outcome.ACQUIRED; // reentrant
        }
        if (!enqueue) {
            return Outcome.BUSY;
        }
        enqueueIfAbsent(lockName, lockKey, processId, stepExecutionId);
        if (readsFromASnapshot()) {
            // A release that began before this one queued would not see it, on PostgreSQL not even with FOR UPDATE.
            // With the lock row changed since, the database refuses that release and it starts over.
            jdbcTemplate.update("UPDATE process_lock SET holder_process_id = holder_process_id WHERE id = ?", id);
        }
        return Outcome.ENQUEUED;
    }

    @Override
    public Optional<Grant> release(String lockName, String lockKey, String processId) {
        migrateLegacyRowIds();
        return transactionTemplate.execute(status -> releaseInTx(lockName, lockKey, processId));
    }

    @Override
    public void pin(String processId) {
        jdbcTemplate.update("UPDATE process_lock SET lease_deadline_at = NULL WHERE holder_process_id = ?"
                + " AND lease_deadline_at IS NOT NULL", processId);
    }

    @Override
    public void unpin(String processId) {
        jdbcTemplate.update("UPDATE process_lock SET lease_deadline_at = ? WHERE holder_process_id = ?"
                + " AND lease_deadline_at IS NULL", newLease(), processId);
    }

    @Override
    public List<Grant> releaseAll(String processId) {
        migrateLegacyRowIds();
        return transactionTemplate.execute(status -> {
            List<Grant> grants = new ArrayList<>();
            for (var lock : heldBy(processId)) {
                releaseInTx(lock.lockName(), lock.lockKey(), processId).ifPresent(grants::add);
            }
            leaveQueues(processId);
            return grants;
        });
    }

    @Override
    public List<Held> heldBy(String processId) {
        return jdbcTemplate.query("SELECT lock_name, lock_key FROM process_lock WHERE holder_process_id = ?",
                (rs, i) -> new Held(rs.getString(1), EmptyKey.fromColumn(rs.getString(2))), processId);
    }

    @Override
    public void leaveQueues(String processId) {
        jdbcTemplate.update("DELETE FROM process_lock_waiter WHERE process_id = ?", processId);
    }

    private Optional<Grant> releaseInTx(String lockName, String lockKey, String processId) {
        String id = rowId(lockName, lockKey);
        String holder = lockRowForUpdate(id);
        if (holder == null || !processId.equals(holder)) {
            return Optional.empty();
        }
        return reassignOrFree(id, lockName, lockKey);
    }

    @Override
    public void expireLeases(LocalDateTime now, java.util.function.Predicate<String> stillNeedsIt,
                             java.util.function.Consumer<Grant> wake) {
        migrateLegacyRowIds();
        var expired = jdbcTemplate.query(
                "SELECT lock_name, lock_key FROM process_lock "
                        + "WHERE lease_deadline_at IS NOT NULL AND lease_deadline_at < ?",
                (rs, i) -> new String[]{rs.getString(1), EmptyKey.fromColumn(rs.getString(2))}, Timestamp.valueOf(now));
        for (String[] lock : expired) {
            try {
                transactionTemplate.executeWithoutResult(status -> expire(lock[0], lock[1], now, stillNeedsIt).ifPresent(wake));
            } catch (RuntimeException e) {
                if (EventFailures.isRetryable(e)) {
                    log.warn("Lock '{}' on '{}' expired but its next waiter could not be woken; the next pass tries again",
                            lock[0], lock[1], e);
                    continue;
                }
                // A waiter that can never be woken (its step is gone) must not keep the key: it is admitted
                // all the same, and the lease it gets passes the lock on when it expires.
                log.error("Lock '{}' on '{}' expired and its next waiter cannot be woken", lock[0], lock[1], e);
                transactionTemplate.executeWithoutResult(status -> expire(lock[0], lock[1], now, stillNeedsIt));
            }
        }
    }

    /** Hands one expired lock over, in the caller's transaction; empty when it is freed, renewed or no longer expired. */
    private Optional<Grant> expire(String lockName, String lockKey, LocalDateTime now,
                                   java.util.function.Predicate<String> stillNeedsIt) {
        String id = rowId(lockName, lockKey);
        // Re-lock and re-check the deadline: another pod may have released or renewed it since the scan.
        String holder = lockRowForUpdate(id);
        if (holder == null || !leaseExpired(id, now)) {
            return Optional.empty();
        }
        if (stillNeedsIt.test(holder)) {
            jdbcTemplate.update("UPDATE process_lock SET lease_deadline_at = ? WHERE id = ?", newLease(), id);
            return Optional.empty();
        }
        return reassignOrFree(id, lockName, lockKey);
    }

    private boolean leaseExpired(String id, LocalDateTime now) {
        var deadline = jdbcTemplate.query(
                "SELECT lease_deadline_at FROM process_lock WHERE id = ?",
                (rs, i) -> rs.getTimestamp(1), id);
        return !deadline.isEmpty() && deadline.get(0) != null
                && deadline.get(0).toLocalDateTime().isBefore(now);
    }

    /** Hand the (already row-locked) lock to the earliest waiter, or free it if none wait. */
    private Optional<Grant> reassignOrFree(String id, String lockName, String lockKey) {
        // The first waiter by fetching one row, not LIMIT 1: Oracle has no LIMIT.
        // Whoever queued since this transaction began is there too, in an isolation that would hide it: nobody else
        // would ever wake it, once the lock is free.
        boolean snapshot = readsFromASnapshot();
        List<String[]> next = jdbcTemplate.query(connection -> {
                    var statement = connection.prepareStatement("SELECT id, process_id, step_execution_id FROM process_lock_waiter "
                            + "WHERE lock_name = ? AND lock_key = ? ORDER BY enqueued_at, id" + (snapshot ? " FOR UPDATE" : ""));
                    statement.setString(1, lockName);
                    statement.setString(2, keyColumn(connection, lockKey));
                    statement.setMaxRows(1);
                    return statement;
                },
                (rs, i) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)});
        if (!next.isEmpty()) {
            String waiterRowId = next.get(0)[0];
            String waiterProcess = next.get(0)[1];
            String waiterStep = next.get(0)[2];
            if (snapshot && jdbcTemplate.queryForList("SELECT id FROM process_lock_waiter WHERE id = ?", waiterRowId).isEmpty()) {
                // Nor would this transaction see the step it has to wake: what let go does it again, in a new one.
                throw new CannotAcquireLockException("Process " + waiterProcess + " queued for lock '" + lockName + "' on '"
                        + lockKey + "' after the transaction that releases it began");
            }
            jdbcTemplate.update("DELETE FROM process_lock_waiter WHERE id = ?", waiterRowId);
            jdbcTemplate.update(
                    "UPDATE process_lock SET holder_process_id = ?, holder_step_execution_id = ?, "
                            + "acquired_at = ?, lease_deadline_at = ? WHERE id = ?",
                    waiterProcess, waiterStep, Timestamp.valueOf(EngineClock.now()), newLease(), id);
            return Optional.of(new Grant(lockName, lockKey, waiterProcess, waiterStep));
        }
        jdbcTemplate.update("DELETE FROM process_lock WHERE id = ?", id);
        return Optional.empty();
    }

    /**
     * Inserts the lock row under a savepoint of the current transaction: true if inserted, false if
     * another acquirer's row has the key (the savepoint rolled back to, the transaction still usable).
     */
    private boolean insertUnderSavepoint(String id, String lockName, String lockKey, String processId,
                                         String stepExecutionId) {
        Boolean inserted = jdbcTemplate.execute((ConnectionCallback<Boolean>) con -> {
            var savepoint = con.setSavepoint();
            try (var ps = con.prepareStatement("INSERT INTO process_lock (id, lock_name, lock_key, holder_process_id, "
                    + "holder_step_execution_id, acquired_at, lease_deadline_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, id);
                ps.setString(2, lockName);
                ps.setString(3, keyColumn(con, lockKey));
                ps.setString(4, processId);
                ps.setString(5, stepExecutionId);
                ps.setTimestamp(6, Timestamp.valueOf(EngineClock.now()));
                ps.setTimestamp(7, newLease());
                ps.executeUpdate();
            } catch (java.sql.SQLException e) {
                if (isDuplicateKey(e)) {
                    con.rollback(savepoint);
                    return false;
                }
                throw e;
            }
            try {
                con.releaseSavepoint(savepoint);
            } catch (java.sql.SQLException | UnsupportedOperationException ignored) {
                // some drivers release savepoints only at commit
            }
            return true;
        });
        return Boolean.TRUE.equals(inserted);
    }

    private boolean readsFromASnapshot() {
        if (snapshots == null) {
            snapshots = jdbcTemplate.execute((ConnectionCallback<Boolean>) JdbcCommittedView::readsFromASnapshot);
        }
        return snapshots;
    }

    private String keyColumn(java.sql.Connection con, String lockKey) throws java.sql.SQLException {
        return EmptyKey.toColumn(lockKey, rowLockWait.isOracle(con));
    }

    /**
     * Whether the row was there already. Not the whole of SQLState class 23: a NULL refused or a text too long for
     * its column is there too on some databases, and no retry finds the row that was taken for another's.
     * PostgreSQL and H2 say 23505; MariaDB and Oracle only 23000, with their own codes (1062, ORA-00001).
     */
    static boolean isDuplicateKey(java.sql.SQLException e) {
        var state = e.getSQLState();
        return "23505".equals(state)
                || (state != null && state.startsWith("23") && (e.getErrorCode() == 1062 || e.getErrorCode() == 1));
    }

    /**
     * Takes {@code SELECT … FOR UPDATE} on the lock row and returns its current holder, or null if
     * the row does not exist yet. The query timeout bounds the wait so a stuck holder never wedges
     * an acquirer forever.
     */
    private String lockRowForUpdate(String id) {
        return jdbcTemplate.execute((ConnectionCallback<String>) con -> {
            try (var ps = con.prepareStatement(
                    "SELECT holder_process_id FROM process_lock WHERE id = ? FOR UPDATE"
                            + rowLockWait.clause(con, waitTimeoutSeconds))) {
                ps.setQueryTimeout(rowLockWait.queryTimeout(con, waitTimeoutSeconds));
                ps.setString(1, id);
                try (var rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        });
    }

    private void enqueueIfAbsent(String lockName, String lockKey, String processId, String stepExecutionId) {
        String keyColumn = jdbcTemplate.execute((ConnectionCallback<String>) con -> keyColumn(con, lockKey));
        Integer already = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM process_lock_waiter WHERE lock_name = ? AND lock_key = ? AND process_id = ?",
                Integer.class, lockName, keyColumn, processId);
        if (already != null && already > 0) {
            return; // idempotent: this process is already queued for the key
        }
        jdbcTemplate.update(
                "INSERT INTO process_lock_waiter (id, lock_name, lock_key, process_id, step_execution_id, "
                        + "enqueued_at) VALUES (?, ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), lockName, keyColumn, processId, stepExecutionId,
                Timestamp.valueOf(EngineClock.now()));
    }
}
