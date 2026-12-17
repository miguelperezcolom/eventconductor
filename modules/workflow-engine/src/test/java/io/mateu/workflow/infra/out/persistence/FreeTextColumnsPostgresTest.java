package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** Free-text columns on PostgreSQL, schema from the engine's PostgreSQL migrations. Skipped without Docker. */
class FreeTextColumnsPostgresTest extends FreeTextColumnsContract {

    @Override
    DataSource newMigratedDatabase() {
        return PostgresTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }
}
