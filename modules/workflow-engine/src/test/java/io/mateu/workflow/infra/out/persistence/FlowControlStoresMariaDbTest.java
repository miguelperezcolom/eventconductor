package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** The flow-control stores on MariaDB, schema from the engine's MariaDB migrations. Skipped without Docker. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-mariadb")
class FlowControlStoresMariaDbTest extends FlowControlStoresContract {

    @Override
    DataSource newMigratedDatabase() {
        return MariaDbTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }
}
