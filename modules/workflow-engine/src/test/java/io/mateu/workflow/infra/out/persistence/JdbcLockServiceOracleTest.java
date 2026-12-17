package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

/** {@link JdbcLockService} on Oracle. Skipped without Docker. */
class JdbcLockServiceOracleTest extends JdbcLockServiceContract {

    @Override
    HikariDataSource newMigratedDatabase() {
        return OracleTestDatabase.freshMigratedDatabase();
    }
}
