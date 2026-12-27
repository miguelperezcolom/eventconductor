package io.mateu.workflow.worker.sql;

import io.mateu.workflow.worker.api.ReplyNotAcceptedException;
import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * Empties the table of an {@code overwrite} job, one job at a time: a second one for the same table waits
 * until the first has committed or rolled back. Without that, neither would see the other's rows and both
 * copies would stay.
 *
 * <p>The wait asks for the lock again and again rather than once for good, so it ends when the task is
 * cancelled, when the worker stops, and when it has lasted too long. It comes before anything is written.
 *
 * <p>No privilege is needed beyond deleting from the table. Only Oracle, and PostgreSQL in REPEATABLE READ,
 * lock the table itself, against other writers, until the job ends; PostgreSQL otherwise, MariaDB, MySQL
 * and SQL Server take a lock only these jobs know. Any other database only orders the jobs of this JVM.
 */
public final class OverwriteTarget {

    private static final Logger log = LoggerFactory.getLogger(OverwriteTarget.class);

    /** How long a job waits for the ones before it when it has no time of its own. */
    public static final Duration DEFAULT_WAIT = Duration.ofMinutes(30);

    /** The first half of PostgreSQL's two-number lock key; the engine's own locks use the one-number space. */
    private static final int POSTGRES_SPACE = 0x45_43_4F_57;
    private static final long PAUSE_MS = 500;

    private static final Map<String, Semaphore> LOCAL = new ConcurrentHashMap<>();
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    private volatile boolean stopping;

    private record Database(String product, int version, int isolation, String url) {
    }

    /** One attempt to take the lock, which may itself wait a second. */
    private interface Attempt {
        boolean taken(Connection con) throws SQLException;
    }

    /** The worker is stopping: whoever waits gives up, and the task is delivered again. */
    public void stop() {
        stopping = true;
    }

    public void start() {
        stopping = false;
    }

    /**
     * Waits for its turn and deletes every row. Call it inside the job's transaction, whose end lets the
     * next one in.
     *
     * @param table   a checked table name ({@link SqlJobHandler#TABLE}), never a value from a process
     * @param context tells whether the task was cancelled; may be null
     * @param limit   the longest wait; after it the job fails with {@code OVERWRITE_TIMEOUT}, to be retried
     */
    public void empty(JdbcTemplate jdbc, String table, TaskContext context, Duration limit) {
        var database = jdbc.execute((ConnectionCallback<Database>) con -> new Database(
                con.getMetaData().getDatabaseProductName(), con.getMetaData().getDatabaseMajorVersion(),
                con.getTransactionIsolation(), con.getMetaData().getURL()));
        var attempt = attempt(jdbc, database, table);
        var started = System.nanoTime();
        while (!Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) attempt::taken))) {
            if (context != null && context.isCancelled()) {
                throw new TaskFailure("CANCELLED", "the job was cancelled while it waited for another one that overwrites "
                        + table + "; nothing was written", false);
            }
            if (System.nanoTime() - started > limit.toNanos()) {
                throw new TaskFailure("OVERWRITE_TIMEOUT", "another job that overwrites " + table + " has not finished in "
                        + limit + "; nothing was written");
            }
            pause(table);
        }
        jdbc.update("delete from " + table);
    }

    private void pause(String table) {
        try {
            if (!stopping) {
                Thread.sleep(PAUSE_MS);
                return;
            }
        } catch (InterruptedException e) {
            // Told to the thread again once the transaction is over: Oracle's driver cannot roll back interrupted.
            atTheEnd(Thread.currentThread()::interrupt);
        }
        // Not the step's failure: unanswered, the task is delivered again to a worker that stays.
        var why = "the worker is stopping while a job waits to overwrite " + table;
        throw new ReplyNotAcceptedException(why, new CannotAcquireLockException(why));
    }

    private static Attempt attempt(JdbcTemplate jdbc, Database database, String table) {
        var product = database.product().toLowerCase(Locale.ROOT);
        if (product.equals("postgresql") && database.version() >= 10) {
            return database.isolation() == Connection.TRANSACTION_REPEATABLE_READ
                    // Any query would fix what the transaction sees before the wait; this statement does not.
                    ? con -> lockTable(con, "lock table " + table + " in share row exclusive mode nowait")
                    : con -> ask(con, "select case when pg_try_advisory_xact_lock(" + POSTGRES_SPACE
                            + ", to_regclass(?)::oid::int) is false then 0 else 1 end", table);
        }
        if (product.equals("mariadb") || product.equals("mysql")) {
            return con -> lockByName(con, jdbc, table);
        }
        if (product.equals("oracle")) {
            return con -> lockTable(con, "lock table " + table + " in share row exclusive mode wait 1");
        }
        if (product.equals("microsoft sql server")) {
            // The driver's transaction starts with the first table read, and the lock needs one.
            return con -> ask(con, "set nocount on; declare @table nvarchar(255) = ?, @taken int; "
                    + "select top 1 @taken = object_id from sys.objects; "
                    + "set @table = concat('ec-overwrite:', coalesce(cast(object_id(@table) as nvarchar(20)), @table)); "
                    + "exec @taken = sp_getapplock @Resource = @table, @LockMode = 'Exclusive', "
                    + "@LockOwner = 'Transaction', @LockTimeout = 1000; "
                    + "if @taken < -1 throw 50000, 'could not take the lock of the overwrite jobs', 1; "
                    + "select case when @taken >= 0 then 1 else 0 end", table);
        }
        return con -> lockInThisJvm(database, table);
    }

    /** Runs a query that answers 1 when the lock is taken. */
    private static boolean ask(Connection con, String sql, String table) throws SQLException {
        try (var statement = con.prepareStatement(sql)) {
            statement.setString(1, table);
            try (var rs = statement.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    private static boolean lockTable(Connection con, String sql) throws SQLException {
        var before = con.setSavepoint(); // on PostgreSQL a refusal spoils the transaction
        try (var statement = con.createStatement()) {
            statement.execute(sql);
            return true;
        } catch (SQLException e) {
            var busy = "55P03".equals(e.getSQLState()) || e.getErrorCode() == 54 || e.getErrorCode() == 30006;
            if (!busy) {
                throw e;
            }
            con.rollback(before);
            return false;
        }
    }

    /** The lock is the session's, not the transaction's: it is let go once the transaction is over. */
    private static boolean lockByName(Connection con, JdbcTemplate jdbc, String table) throws SQLException {
        var name = "concat('ec-overwrite:', md5(lower(" + (table.contains(".") ? "?" : "concat(database(), '.', ?)") + ")))";
        if (!ask(con, "select get_lock(" + name + ", 1)", table)) {
            return false;
        }
        atTheEnd(() -> jdbc.queryForObject("select release_lock(" + name + ")", Integer.class, table));
        return true;
    }

    private static boolean lockInThisJvm(Database database, String table) {
        if (!database.product().equals("H2") && WARNED.add(database.url())) {
            log.warn("On {} two 'overwrite' jobs for the same table are only kept apart within one worker process: "
                    + "do not run them on several at once", database.product());
        }
        var bare = table.substring(table.indexOf('.') + 1).toLowerCase(Locale.ROOT);
        var lock = LOCAL.computeIfAbsent(database.url() + "|" + bare, key -> new Semaphore(1));
        if (!lock.tryAcquire()) {
            return false;
        }
        atTheEnd(lock::release);
        return true;
    }

    private static void atTheEnd(Runnable release) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                release.run();
            }
        });
    }
}
