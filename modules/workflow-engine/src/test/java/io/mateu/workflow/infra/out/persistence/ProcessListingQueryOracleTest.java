package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** The process listing query on Oracle, schema from the engine's Oracle migrations. Skipped without Docker. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-oracle")
class ProcessListingQueryOracleTest extends ProcessListingQueryContract {

    @Override
    DataSource newMigratedDatabase() {
        return OracleTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }
}
