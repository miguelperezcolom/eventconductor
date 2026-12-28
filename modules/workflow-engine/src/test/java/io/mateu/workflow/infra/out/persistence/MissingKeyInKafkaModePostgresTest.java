package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import io.mateu.workflow.infra.out.async.MissingKeyInKafkaModeTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import javax.sql.DataSource;

/** What waits for an encryption key, on PostgreSQL and with the schema of a deployment. */
class MissingKeyInKafkaModePostgresTest extends MissingKeyInKafkaModeTest {

    private HikariDataSource database;

    @BeforeAll
    static void docker() {
        PostgresTestDatabase.assumeDocker();
    }

    @Override
    protected DataSource database() {
        database = PostgresTestDatabase.freshMigratedDatabase();
        return database;
    }

    @AfterEach
    void closeDatabase() {
        database.close();
    }
}
