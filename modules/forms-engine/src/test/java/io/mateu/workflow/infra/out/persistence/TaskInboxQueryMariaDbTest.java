package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** The task inbox on a real MariaDB (Testcontainers); skipped without Docker. */
class TaskInboxQueryMariaDbTest extends TaskInboxQueryContract {

    @Override
    DataSource newDatabase() {
        return FormsMariaDbTestDatabase.freshDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }
}
