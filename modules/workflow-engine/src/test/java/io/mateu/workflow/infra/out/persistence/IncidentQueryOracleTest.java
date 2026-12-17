package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** The incidents query on Oracle, schema from the engine's Oracle migrations. Skipped without Docker. */
class IncidentQueryOracleTest extends IncidentQueryContract {

    @Override
    DataSource newMigratedDatabase() {
        return OracleTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }
}
