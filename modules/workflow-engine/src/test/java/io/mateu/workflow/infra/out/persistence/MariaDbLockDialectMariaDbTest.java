package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import java.sql.Statement;

/** {@link MariaDbLockDialect} against a real MariaDB: named locks and the outbox claim. Skipped without Docker. */
class MariaDbLockDialectMariaDbTest extends DbLockDialectContract {

    @Override
    HikariDataSource newMigratedDatabase() {
        return MariaDbTestDatabase.freshMigratedDatabase();
    }

    @Override
    DbLockDialect newDialect() {
        return new MariaDbLockDialect();
    }

    @Override
    void lockTimeout(Statement statement, int seconds) throws java.sql.SQLException {
        statement.execute("SET SESSION innodb_lock_wait_timeout = " + seconds);
    }
}
