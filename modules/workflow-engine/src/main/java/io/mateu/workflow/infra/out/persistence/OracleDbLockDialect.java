package io.mateu.workflow.infra.out.persistence;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;

/**
 * Uses Oracle DBMS_LOCK for session-scoped advisory locks equivalent to PostgreSQL's pg_advisory_lock.
 * Requires EXECUTE privilege on DBMS_LOCK (grant by DBA: GRANT EXECUTE ON SYS.DBMS_LOCK TO <user>).
 * The lock name is turned into a handle by {@code ALLOCATE_UNIQUE_AUTONOMOUS} — not {@code ALLOCATE_UNIQUE}, which
 * commits the caller's transaction. release_on_commit => FALSE means the lock persists until explicitly released or
 * the session ends.
 *
 * <p>These locks are the whole database's, so the name carries the schema: two installations with a schema each must
 * not hold each other's jobs up.
 *
 * <p><b>Rolling upgrades.</b> Up to 2.58.4 the name was the bare id, taken in exclusive mode, and the embedded relay
 * has nothing but this lock to keep two nodes from dispatching the same row. So the bare name is taken as well, in
 * <b>shared</b> mode: a node of an earlier version and one of this never run together, and those of this version, of
 * any schema, do not get in each other's way.
 */
public class OracleDbLockDialect implements DbLockDialect {

    /** Declares and sets {@code l_name}, this schema's name for the lock id in the first parameter. */
    private static final String OWN_NAME =
            "DECLARE l_id VARCHAR2(40) := ?; l_name VARCHAR2(128); l_h VARCHAR2(128); l_all VARCHAR2(128); "
            + "l_r INTEGER; l_x INTEGER; BEGIN "
            + "SELECT 'ec:' || RAWTOHEX(STANDARD_HASH(SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA'), 'MD5')) || ':' || l_id "
            + "INTO l_name FROM dual; "
            + "DBMS_LOCK.ALLOCATE_UNIQUE_AUTONOMOUS(l_name, l_h); "
            + "DBMS_LOCK.ALLOCATE_UNIQUE_AUTONOMOUS(l_id, l_all); ";

    @Override
    public boolean tryLock(Connection con, long lockId) throws SQLException {
        try (CallableStatement cs = con.prepareCall(OWN_NAME
                + "l_r := DBMS_LOCK.REQUEST(l_h, DBMS_LOCK.X_MODE, 0, FALSE); "
                + "IF l_r = 0 THEN "
                + "  l_r := DBMS_LOCK.REQUEST(l_all, DBMS_LOCK.S_MODE, 0, FALSE); "
                + "  IF l_r <> 0 THEN l_x := DBMS_LOCK.RELEASE(l_h); END IF; "
                + "END IF; "
                + "? := l_r; END;")) {
            cs.setString(1, String.valueOf(lockId));
            cs.registerOutParameter(2, Types.INTEGER);
            cs.execute();
            return cs.getInt(2) == 0; // 0 = acquired, 1 = timeout (already held)
        }
    }

    /** A lock id no engine lock uses: taken and released once at startup to prove DBMS_LOCK is usable. */
    static final long VERIFY_LOCK_ID = -0x45435645524946L;

    @Override
    public void verify(Connection con) throws SQLException {
        try {
            if (tryLock(con, VERIFY_LOCK_ID)) {
                unlock(con, VERIFY_LOCK_ID);
            }
        } catch (SQLException e) {
            if (String.valueOf(e.getMessage()).contains("DBMS_LOCK")) {
                var user = con.getMetaData().getUserName();
                throw new IllegalStateException("EventConductor on Oracle needs EXECUTE on SYS.DBMS_LOCK for its locks"
                        + " (the outbox relay, the schedulers, the HTTP task queue): without it no process would ever"
                        + " run. A DBA grants it once: GRANT EXECUTE ON SYS.DBMS_LOCK TO " + user + ";", e);
            }
            throw e;
        }
    }

    @Override
    public void unlock(Connection con, long lockId) throws SQLException {
        try (CallableStatement cs = con.prepareCall(OWN_NAME
                // RELEASE is a function: 0 released, 4 not held — either way the lock is not ours any more.
                + "l_r := DBMS_LOCK.RELEASE(l_all); l_x := DBMS_LOCK.RELEASE(l_h); END;")) {
            cs.setString(1, String.valueOf(lockId));
            cs.execute();
        }
    }

    /** No limit inside: the caller fetches at most the limit — see {@link DbLockDialect#claimLimitsByFetch()}. */
    @Override
    public String claimPendingOutboxSql() {
        return "SELECT id FROM outbox_message_entity WHERE status = 'Pending' "
                + "ORDER BY timestamp, id FOR UPDATE SKIP LOCKED";
    }

    @Override
    public boolean emptyTextIsNull() {
        return true;
    }

    @Override
    public boolean claimLimitsByFetch() {
        return true;
    }

    /** No {@code LIMIT} here either — same {@code ROWNUM}-outside-the-sort shape as the claim. */
    @Override
    public String selectSentOutboxToPurgeSql() {
        return "SELECT id FROM (SELECT id FROM outbox_message_entity "
                + "WHERE status = 'Sent' AND timestamp < ? ORDER BY timestamp) WHERE ROWNUM <= ?";
    }

    /** Like the outbox claim: no limit parameter, bounded by the caller's fetch. */
    @Override
    public String claimHttpTasksSql(int topicCount) {
        return "SELECT id FROM http_task WHERE topic IN (" + DbLockDialect.placeholders(topicCount)
                + ") AND cancelled = ? AND (lease_until IS NULL OR lease_until < ?) ORDER BY priority DESC, created_at "
                + "FOR UPDATE SKIP LOCKED";
    }
}
