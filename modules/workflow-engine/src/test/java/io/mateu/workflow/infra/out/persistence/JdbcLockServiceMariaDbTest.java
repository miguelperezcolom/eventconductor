package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

/** {@link JdbcLockService} on MariaDB. Skipped without Docker. */
class JdbcLockServiceMariaDbTest extends JdbcLockServiceContract {

    @Override
    HikariDataSource newMigratedDatabase() {
        return MariaDbTestDatabase.freshMigratedDatabase();
    }
}
