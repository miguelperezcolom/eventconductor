package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.UUID;

/** The retention purge's SQL on H2 in PostgreSQL mode — the embedded deployment, and every build. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-h2")
class ProcessPurgeH2Test extends ProcessPurgeContract {

    @Override
    DataSource newMigratedDatabase() {
        var ds = new DriverManagerDataSource(
                "jdbc:h2:mem:purge-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        PostgresTestDatabase.migrate(ds);
        return ds;
    }

    @Override
    void dispose(DataSource dataSource) {
        // In-memory; nothing to release.
    }

    @Override
    DataSource newDatabaseMigratedTo(String version) {
        var ds = new DriverManagerDataSource(
                "jdbc:h2:mem:purge-legacy-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        PostgresTestDatabase.migrateTo(ds, version);
        return ds;
    }
}
