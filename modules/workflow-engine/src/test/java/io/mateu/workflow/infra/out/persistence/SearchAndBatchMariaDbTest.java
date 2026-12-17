package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** Search attributes and batch operations on MariaDB, schema from the engine's MariaDB migrations. Skipped without Docker. */
class SearchAndBatchMariaDbTest extends SearchAndBatchContract {

    @Override
    DataSource newMigratedDatabase() {
        return MariaDbTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }
}
