package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;

/** {@link JdbcLockService} on Oracle. Skipped without Docker. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-oracle")
class JdbcLockServiceOracleTest extends JdbcLockServiceContract {

    @Override
    HikariDataSource newMigratedDatabase() {
        return OracleTestDatabase.freshMigratedDatabase();
    }
}
