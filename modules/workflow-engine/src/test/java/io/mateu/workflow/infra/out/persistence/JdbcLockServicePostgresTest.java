package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

/** {@link JdbcLockService} on PostgreSQL. Skipped without Docker. */
class JdbcLockServicePostgresTest extends JdbcLockServiceContract {

    @Override
    HikariDataSource newMigratedDatabase() {
        return PostgresTestDatabase.freshMigratedDatabase();
    }
}
