package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;

/** {@link JdbcLockService} on MariaDB. Skipped without Docker. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-mariadb")
class JdbcLockServiceMariaDbTest extends JdbcLockServiceContract {

    @Override
    HikariDataSource newMigratedDatabase() {
        return MariaDbTestDatabase.freshMigratedDatabase();
    }
}
