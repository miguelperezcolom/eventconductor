package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import java.sql.Statement;

/** {@link OracleDbLockDialect} against a real Oracle: DBMS_LOCK and the outbox claim. Skipped without Docker. */
class OracleDbLockDialectOracleTest extends DbLockDialectContract {

    @Override
    HikariDataSource newMigratedDatabase() {
        return OracleTestDatabase.freshMigratedDatabase();
    }

    @Override
    DbLockDialect newDialect() {
        return new OracleDbLockDialect();
    }

    /** Oracle has no session-wide row-lock timeout; a claim that blocked would hang the test, not fail it. */
    @Override
    void lockTimeout(Statement statement, int seconds) {
    }
}
