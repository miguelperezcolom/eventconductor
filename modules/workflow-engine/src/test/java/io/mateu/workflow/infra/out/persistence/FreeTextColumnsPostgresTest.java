package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/** Free-text columns on PostgreSQL, schema from the engine's PostgreSQL migrations. Skipped without Docker. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-postgres")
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
