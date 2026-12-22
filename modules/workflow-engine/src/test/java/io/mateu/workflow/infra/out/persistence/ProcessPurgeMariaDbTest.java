package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** The retention purge's SQL on MariaDB, schema from the engine's MariaDB migrations. Skipped without Docker. */
class ProcessPurgeMariaDbTest extends ProcessPurgeContract {

    @Override
    DataSource newMigratedDatabase() {
        return MariaDbTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }

    /** MariaDB's migrations start at the baseline: there is no older MariaDB schema to upgrade from. */
    @Override
    DataSource newDatabaseMigratedTo(String version) {
        org.junit.jupiter.api.Assumptions.abort("MariaDB has no schema older than its baseline");
        return null;
    }
}
