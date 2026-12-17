package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** The AI usage ledger on MariaDB, schema from the engine's MariaDB migrations. Skipped without Docker. */
class AiUsageStoreMariaDbTest extends AiUsageStoreContract {

    @Override
    DataSource newMigratedDatabase() {
        return MariaDbTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }
}
