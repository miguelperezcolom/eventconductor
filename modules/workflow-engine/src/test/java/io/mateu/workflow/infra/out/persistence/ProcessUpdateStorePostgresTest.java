package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** The process-update store on PostgreSQL — its unique key under concurrent inserts included. Skipped without Docker. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-postgres")
class ProcessUpdateStorePostgresTest extends ProcessUpdateStoreContract {

    @Override
    DataSource newMigratedDatabase() {
        return PostgresTestDatabase.freshMigratedDatabase();
    }

    @Override
    void dispose(DataSource dataSource) {
        ((HikariDataSource) dataSource).close();
    }
}
