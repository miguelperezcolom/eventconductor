package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** The analytics read model on MariaDB, schema from the engine's MariaDB migrations. Skipped without Docker. */
class AnalyticsReadModelMariaDbTest extends AnalyticsReadModelContract {

    @Override
    DataSource newMigratedDatabase() {
        return MariaDbTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }

    @Override
    DbLockDialect dialect() {
        return new MariaDbLockDialect();
    }
}
