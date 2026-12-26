package io.mateu.workflow.infra.out.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;

/**
 * The bound a {@code SELECT … FOR UPDATE} carries in the statement itself, next to the driver's query timeout.
 *
 * <p>Oracle's own is {@code WAIT n}. Its driver cancels a timed-out statement with an out-of-band break, which a
 * proxy or a container's port forward can drop — the wait would then outlast the query timeout. The clause makes
 * the database give up itself (ORA-30006/ORA-00054). The other databases honour the query timeout and need nothing.
 */
final class RowLockWait {

    /** Null until the first lock is taken: whether the database is Oracle. */
    private volatile Boolean oracle;

    /** To append after {@code FOR UPDATE}; empty where the query timeout is enough. */
    String clause(Connection con, int seconds) throws SQLException {
        return isOracle(con) ? " WAIT " + Math.max(1, seconds) : "";
    }

    boolean isOracle(Connection con) throws SQLException {
        if (oracle == null) {
            oracle = con.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT).contains("oracle");
        }
        return oracle;
    }
}
