package io.mateu.workflow.infra.out.persistence;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Uses MariaDB/MySQL named locks (GET_LOCK / RELEASE_LOCK).
 *
 * <p>A named lock is the whole server's, so the name carries the database: two installations with a database each on
 * one server must not hold each other's jobs up. Hashed, for a name is 64 characters at most.
 *
 * <p><b>Rolling upgrades.</b> Up to 2.58.4 the name was the bare id, one for every installation of the server. A
 * node of that version knows only that name, and the embedded relay has nothing but this lock to keep two nodes from
 * dispatching the same row. So the bare name is taken as well: an old node and a new one never run together. If
 * another installation's node of this version has it — the marker says so, held by the same session — no old node
 * does, and this one goes ahead without it.
 *
 * <p>Named locks are connection-scoped and are released automatically when the connection is closed.
 */
public class MariaDbLockDialect implements DbLockDialect {

    /** This database's name for a lock id: at most 56 characters. */
    private static final String OWN_NAME = "CONCAT('ec:', MD5(LOWER(COALESCE(DATABASE(), ''))), ':', ?)";

    /** Held, next to the server-wide name, by a node that also holds its database's own. */
    private static final String MARKER_NAME = "CONCAT('ec:by-database:', ?)";

    @Override
    public boolean tryLock(Connection con, long lockId) throws SQLException {
        if (!isTrue(con, "SELECT GET_LOCK(" + OWN_NAME + ", 0)", lockId)) {
            return false;
        }
        if (isTrue(con, "SELECT GET_LOCK(?, 0)", lockId)) {
            isTrue(con, "SELECT GET_LOCK(" + MARKER_NAME + ", 0)", lockId);
            return true;
        }
        if (isTrue(con, "SELECT IS_USED_LOCK(?) = IS_USED_LOCK(" + MARKER_NAME + ")", lockId, lockId)) {
            return true;
        }
        isTrue(con, "SELECT RELEASE_LOCK(" + OWN_NAME + ")", lockId);
        return false;
    }

    @Override
    public void unlock(Connection con, long lockId) throws SQLException {
        // Releasing a name this session does not hold does nothing.
        isTrue(con, "SELECT RELEASE_LOCK(" + MARKER_NAME + ")", lockId);
        isTrue(con, "SELECT RELEASE_LOCK(?)", lockId);
        isTrue(con, "SELECT RELEASE_LOCK(" + OWN_NAME + ")", lockId);
    }

    private static boolean isTrue(Connection con, String sql, long... lockIds) throws SQLException {
        try (var ps = con.prepareStatement(sql)) {
            for (int i = 0; i < lockIds.length; i++) {
                ps.setString(i + 1, String.valueOf(lockIds[i]));
            }
            try (var rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    @Override
    public String claimPendingOutboxSql() {
        return "SELECT id FROM outbox_message_entity WHERE status = 'Pending' "
                + "ORDER BY timestamp, id LIMIT ? FOR UPDATE SKIP LOCKED";
    }
}
