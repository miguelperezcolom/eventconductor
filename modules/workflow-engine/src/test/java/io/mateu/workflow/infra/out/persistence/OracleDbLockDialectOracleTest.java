package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;

import java.sql.Statement;

/** {@link OracleDbLockDialect} against a real Oracle: DBMS_LOCK and the outbox claim. Skipped without Docker. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-oracle")
class OracleDbLockDialectOracleTest extends DbLockDialectContract {

    @Override
    HikariDataSource newMigratedDatabase() {
        return OracleTestDatabase.freshMigratedDatabase();
    }

    @Override
    DbLockDialect newDialect() {
        return new OracleDbLockDialect();
    }

    @Override
    Boolean tryLockAsAnEarlierVersion(java.sql.Connection con, long lockId) throws java.sql.SQLException {
        try (var call = con.prepareCall("DECLARE l_h VARCHAR2(128); BEGIN "
                + "DBMS_LOCK.ALLOCATE_UNIQUE_AUTONOMOUS(?, l_h); "
                + "? := DBMS_LOCK.REQUEST(l_h, DBMS_LOCK.X_MODE, 0, FALSE); END;")) {
            call.setString(1, String.valueOf(lockId));
            call.registerOutParameter(2, java.sql.Types.INTEGER);
            call.execute();
            return call.getInt(2) == 0;
        }
    }

    @Override
    void unlockAsAnEarlierVersion(java.sql.Connection con, long lockId) throws java.sql.SQLException {
        try (var call = con.prepareCall("DECLARE l_h VARCHAR2(128); l_r INTEGER; BEGIN "
                + "DBMS_LOCK.ALLOCATE_UNIQUE_AUTONOMOUS(?, l_h); l_r := DBMS_LOCK.RELEASE(l_h); END;")) {
            call.setString(1, String.valueOf(lockId));
            call.execute();
        }
    }

    /**
     * Without the DBMS_LOCK grant every lock call fails, so the outbox relay and every scheduler fail on each pass:
     * the engine took processes (201) and never ran one (the pre-2.53 chaos campaign's Oracle cell). It must refuse
     * to start instead, and say which grant is missing.
     */
    @org.junit.jupiter.api.Test
    void withoutTheDbmsLockGrantTheCheckFailsAndNamesTheGrant() throws Exception {
        try (var ds = OracleTestDatabase.freshDatabase(false); var con = ds.getConnection()) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> new OracleDbLockDialect().verify(con))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("GRANT EXECUTE ON SYS.DBMS_LOCK TO " + ds.getUsername());
        }
        try (var ds = OracleTestDatabase.freshDatabase(true); var con = ds.getConnection()) {
            new OracleDbLockDialect().verify(con);
        }
    }

    /** Oracle has no session-wide row-lock timeout; a claim that blocked would hang the test, not fail it. */
    @Override
    void lockTimeout(Statement statement, int seconds) {
    }
}
