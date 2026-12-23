package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** The retention purge's SQL on Oracle, schema from the engine's Oracle migrations. Skipped without Docker. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-oracle")
class ProcessPurgeOracleTest extends ProcessPurgeContract {

    @Override
    DataSource newMigratedDatabase() {
        return OracleTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }

    /** Oracle's migrations start at the baseline: there is no older MariaDB schema to upgrade from. */
    @Override
    DataSource newDatabaseMigratedTo(String version) {
        org.junit.jupiter.api.Assumptions.abort("Oracle has no schema older than its baseline");
        return null;
    }
}
