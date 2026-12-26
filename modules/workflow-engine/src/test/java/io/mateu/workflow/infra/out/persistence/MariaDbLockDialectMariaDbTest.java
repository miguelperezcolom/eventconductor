package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;

import java.sql.Statement;

/** {@link MariaDbLockDialect} against a real MariaDB: named locks and the outbox claim. Skipped without Docker. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-mariadb")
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
    Boolean tryLockAsAnEarlierVersion(java.sql.Connection con, long lockId) throws java.sql.SQLException {
        try (var statement = con.createStatement(); var rs = statement.executeQuery("SELECT GET_LOCK('" + lockId + "', 0)")) {
            rs.next();
            return rs.getInt(1) == 1;
        }
    }

    @Override
    void unlockAsAnEarlierVersion(java.sql.Connection con, long lockId) throws java.sql.SQLException {
        try (var statement = con.createStatement()) {
            statement.execute("SELECT RELEASE_LOCK('" + lockId + "')");
        }
    }

    @Override
    void lockTimeout(Statement statement, int seconds) throws java.sql.SQLException {
        statement.execute("SET SESSION innodb_lock_wait_timeout = " + seconds);
    }
}
