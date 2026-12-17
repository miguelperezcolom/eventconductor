package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** The task inbox on a real Oracle (Testcontainers); skipped without Docker. */
class TaskInboxQueryOracleTest extends TaskInboxQueryContract {

    @Override
    DataSource newDatabase() {
        return FormsOracleTestDatabase.freshDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }
}
