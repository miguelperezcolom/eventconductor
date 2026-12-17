package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** Sensitive variables at rest on Oracle, schema from the engine's Oracle migrations. Skipped without Docker. */
class SensitiveVariablesStorageOracleTest extends SensitiveVariablesStorageContract {

    @Override
    DataSource newMigratedDatabase() {
        return OracleTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }
}
