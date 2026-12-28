package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import io.mateu.workflow.infra.out.async.MissingKeyInKafkaModeTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import javax.sql.DataSource;

/** What waits for an encryption key, on Oracle and with the schema of a deployment. */
class MissingKeyInKafkaModeOracleTest extends MissingKeyInKafkaModeTest {

    private HikariDataSource database;

    @BeforeAll
    static void docker() {
        OracleTestDatabase.assumeDocker();
    }

    @Override
    protected DataSource database() {
        database = OracleTestDatabase.freshMigratedDatabase();
        return database;
    }

    @AfterEach
    void closeDatabase() {
        database.close();
    }
}
